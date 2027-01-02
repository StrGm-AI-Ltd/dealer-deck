package com.strgmai.dealer.model;

import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTED;
import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTING;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOST;
import static com.strgmai.dealer.api.model.SessionLeaseState.NONE;
import static com.strgmai.dealer.api.model.SessionLeaseState.READY;
import static com.strgmai.dealer.api.model.SessionLeaseState.RELEASED;
import static com.strgmai.dealer.api.model.SessionLeaseState.RELEASED_IDLE;
import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.util.Uuids.uuidV7;
import static java.lang.Math.max;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;

import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.api.model.SessionLeaseState;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.SessionId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An agent session as DEALER's scheduler tracks it: the lease it holds, its requests in flight and its usage. A
 * session holds one lease and queues one lease request at a time (#64). Not thread-safe: the scheduler calls it
 * under its lock.
 */
public final class Session {
    /** What every session id that DEALER makes starts with (D435). */
    public static final String DEALER_SESSION_ID_PREFIX = "dealer-";

    /** The lease that a session holds; its profile and id are set and cleared together. */
    public record HeldLease(ModelProfileRef profileRef, LeaseId id) {}

    /**
     * A mark on the session's lease for eviction. It holds the lease request that needs the lease's room, the
     * eviction's entry in DEALER's history, and the lease state that the mark replaced. It ends with the lease (#572).
     */
    private record EvictionMark(
            LeaseRequest markedFor,
            Eviction eviction,
            SessionLeaseState leaseStateBefore
    ) {}

    private final ClientConfig clientConfig;
    private final SessionId id;
    /**
     * The domain model's inside-only mark: DEALER doesn't know the conversation's history, so the session never runs
     * outside (D384). In v0.6 its one cause is an id that DEALER made (D435).
     */
    private final boolean insideOnly;
    /** The model of the session's lease, or of its last one. */
    private @Nullable ModelName modelName;
    private @Nullable HeldLease heldLease;
    private SessionLeaseState leaseState = NONE;
    /** When the session's lease or its last lease became ready; null until a lease of the session is first ready. */
    private @Nullable Instant leaseReadyAt;
    private Instant lastActivity = now();
    private int inFlight;
    /** Set while the session's lease is marked for eviction. */
    private @Nullable EvictionMark evictionMark;
    private @Nullable LeaseRequest queuedLeaseRequest;
    /**
     * The session's requests that are still being placed, some of them waiting outside the scheduler's lock. The tick
     * doesn't end a session while one is (#606).
     */
    private int requestsBeingPlaced;
    private int requests;
    private long promptTokens;
    private long cachedTokens;
    private long completionTokens;
    // TODO(#104): a money amount with its currency, instead of a bare double. Only the name costUsd gives the currency
    private double costUsd;

    public Session(final ClientConfig clientConfig, final SessionId id) {
        this.clientConfig = clientConfig;
        this.id = id;
        this.insideOnly = isDealerSessionId(id);
    }

    /**
     * A new session's id, for a request without {@code X-Session-Id}: {@value #DEALER_SESSION_ID_PREFIX} and a UUID
     * v7 (D435). The prefix keeps the session inside when a client sends the id again, even after the session has
     * ended or DEALER has restarted.
     */
    public static SessionId newDealerSessionId(final Instant at) {
        return new SessionId(DEALER_SESSION_ID_PREFIX + uuidV7(at));
    }

    /** Whether DEALER made {@code sessionId}. A client that uses the prefix itself only keeps its session inside. */
    public static boolean isDealerSessionId(final SessionId sessionId) {
        return sessionId.value().startsWith(DEALER_SESSION_ID_PREFIX);
    }

    public ClientConfig clientConfig() {
        return clientConfig;
    }

    public SessionId id() {
        return id;
    }

    public boolean insideOnly() {
        return insideOnly;
    }

    /** The reference that DECK knows the session by. */
    public SessionRef ref() {
        return SessionRef.of(clientConfig.name(), id);
    }

    /** Counts a new request, and restarts the session's idle time. */
    public void recordRequest() {
        requests++;
        lastActivity = now();
    }

    /** A request starts being placed, or placed again after a lost lease, so the session can't end meanwhile. */
    public void addRequestBeingPlaced() {
        requestsBeingPlaced++;
    }

    /** A request that {@link #addRequestBeingPlaced} counted is placed, or its placement failed. */
    public void removeRequestBeingPlaced() {
        if (requestsBeingPlaced == 0) {
            throw new IllegalStateException("Session " + ref() + " has no request being placed");
        }
        requestsBeingPlaced--;
    }

    /**
     * Whether the session can end at {@code now}. It can when it holds no lease, and none of its requests runs, waits
     * or is being placed. It must also have been idle for longer than {@code sessionIdle} (#99, #606).
     */
    public boolean canEnd(final Instant now, final Duration sessionIdle) {
        return heldLease == null
                && inFlight == 0
                && queuedLeaseRequest == null
                && requestsBeingPlaced == 0
                && idleTime(now).compareTo(sessionIdle) > 0;
    }

    /** The session's queued lease request, if any. */
    public @Nullable LeaseRequest queuedLeaseRequest() {
        return queuedLeaseRequest;
    }

    public void queueLeaseRequest(final LeaseRequest leaseRequest) {
        queuedLeaseRequest = leaseRequest;
    }

    /** Forgets a queued lease request that was cancelled; a newer one stays. */
    public void forgetQueuedLeaseRequest(final LeaseRequest leaseRequest) {
        if (queuedLeaseRequest == leaseRequest) {
            queuedLeaseRequest = null;
        }
    }

    /**
     * Whether a request for {@code modelName} can use the session's lease: the session holds a lease for that model,
     * and the lease isn't being evicted.
     */
    public boolean canReuseLease(final ModelName modelName) {
        return heldLease != null && !evictPending() && modelName.equals(this.modelName);
    }

    /**
     * Places another request on the lease that {@link #canReuseLease} allowed. The placement keeps the request's
     * {@code arrival}.
     */
    public RequestPlacement reuseLease(final RequestArrival arrival) {
        requireNonNull(heldLease, "canReuse() found a lease");
        inFlight++;
        return new RequestPlacement(this, heldLease.profileRef(), heldLease.id(), arrival);
    }

    public boolean holdsLease() {
        return heldLease != null;
    }

    /** Whether the session holds lease {@code leaseId} on {@code serverRef}. */
    public boolean holds(final LeaseId leaseId, final DeckServerRef serverRef) {
        return heldLease != null && heldLease.id().equals(leaseId) && heldLease.profileRef().serverRef() == serverRef;
    }

    public @Nullable HeldLease heldLease() {
        return heldLease;
    }

    /** Places the session's queued lease request on a lease that DECK has just granted. */
    public RequestPlacement placeOnLease(
            final LeaseRequest leaseRequest,
            final ModelProfileRef profileRef,
            final DeckLease grantedLease
    ) {
        modelName = leaseRequest.modelName();
        heldLease = new HeldLease(profileRef, grantedLease.id());
        if (grantedLease.state() == LeaseState.READY) {
            markReady(grantedLease);
        } else {
            leaseState = SessionLeaseState.fromValue(grantedLease.state().getValue());
        }
        inFlight++;
        queuedLeaseRequest = null;
        return new RequestPlacement(this, profileRef, grantedLease.id(), leaseRequest.arrival());
    }

    public boolean isReady() {
        return leaseState == READY;
    }

    public void markReady(final DeckLease readyLease) {
        leaseState = READY;
        leaseReadyAt = readyLease.readyAt() == null ? now() : readyLease.readyAt();
    }

    /** Ends a request on the session's lease: undoes its in-flight count and adds its usage. */
    public void endRequest(
            final long promptTokens,
            final long cachedTokens,
            final long completionTokens,
            final TokenPrices prices
    ) {
        inFlight = max(0, inFlight - 1);
        lastActivity = now();
        this.promptTokens += promptTokens;
        this.cachedTokens += cachedTokens;
        this.completionTokens += completionTokens;
        costUsd += prices.costUsd(promptTokens, cachedTokens, completionTokens);
    }

    public int inFlight() {
        return inFlight;
    }

    /** Whether the session's lease is to be evicted and its last request has ended. */
    public boolean evictionDue() {
        return evictPending() && inFlight == 0;
    }

    private boolean evictPending() {
        return evictionMark != null;
    }

    /**
     * Marks the session's lease for eviction, for {@code markedFor}, unless it's marked already or hasn't been ready
     * for the minimum lease time. Returns whether it was marked. {@code eviction} is the eviction's entry in the
     * history, which {@link #unmarkEvicting} returns.
     */
    public boolean markEvicting(
            final Instant now,
            final Duration minLease,
            final LeaseRequest markedFor,
            final Eviction eviction
    ) {
        if (evictPending() || withinMinimumLease(now, minLease)) {
            return false;
        }
        evictionMark = new EvictionMark(markedFor, eviction, leaseState);
        leaseState = EVICTING;
        return true;
    }

    /** Whether the session's lease is marked for eviction for {@code leaseRequest}. */
    public boolean isMarkedFor(final LeaseRequest leaseRequest) {
        return evictionMark != null && evictionMark.markedFor() == leaseRequest;
    }

    /**
     * Undoes {@link #markEvicting}, because the lease request that needed the lease's room was cancelled or placed
     * (#572). The lease state goes back to what the mark replaced, unless DECK has reported the lease ready since.
     * Returns the eviction's entry, for the caller to remove from the history.
     */
    public Eviction unmarkEvicting() {
        final var clearedMark = evictionMark;
        if (clearedMark == null) {
            throw new IllegalStateException(ref() + "'s lease isn't marked for eviction");
        }
        if (leaseState == EVICTING) {
            leaseState = clearedMark.leaseStateBefore();
        }
        evictionMark = null;
        return clearedMark.eviction();
    }

    /**
     * DECK no longer has lease {@code lostLeaseId} (#118). If the session still holds that lease, clears it and returns
     * it. Null when the session holds another lease by now: another of the session's requests found the loss and placed
     * the session on that lease.
     */
    public @Nullable HeldLease clearLostLease(final LeaseId lostLeaseId) {
        return heldLease != null && heldLease.id().equals(lostLeaseId) ? clearLease(LOST) : null;
    }

    /** Clears the session's lease and returns it, for the caller to evict on DECK. */
    public @Nullable HeldLease clearLeaseForEviction() {
        return clearLease(EVICTED);
    }

    /**
     * For a model switch: if the session has no requests in flight, clears its lease and returns it for the caller to
     * release on DECK. So the session never holds two leases (#64). Null while it has requests in flight.
     */
    public @Nullable HeldLease clearLeaseForSwitch() {
        return inFlight == 0 ? clearLease(RELEASED) : null;
    }

    /**
     * If the session has been idle for longer than {@code idle}, clears its lease and returns it for release on DECK.
     */
    public @Nullable HeldLease clearLeaseIfIdle(final Instant now, final Duration idle) {
        return inFlight == 0 && !evictPending() && idleTime(now).compareTo(idle) > 0
                ? clearLease(RELEASED_IDLE)
                : null;
    }

    /**
     * Whether the session's lease became ready less than {@code minLease} before {@code now}, so the lease may not be
     * evicted yet.
     */
    private boolean withinMinimumLease(final Instant now, final Duration minLease) {
        return leaseReadyAt != null && leaseReadyAt.plus(minLease).isAfter(now);
    }

    /** How long the session has been idle at {@code now}: zero while it has requests in flight. */
    private Duration idleTime(final Instant now) {
        return inFlight > 0 ? Duration.ZERO : Duration.between(lastActivity, now);
    }

    /**
     * How long the session's lease has been ready at {@code now}. Null while the session holds no lease, or before any
     * lease of the session has been ready.
     */
    // TODO(#513): reset leaseReadyAt when the session's lease changes. Until then, this method can count from an
    // earlier lease's ready time
    private @Nullable Duration leaseAge(final Instant now) {
        return heldLease == null || leaseReadyAt == null ? null : Duration.between(leaseReadyAt, now);
    }

    private @Nullable HeldLease clearLease(final SessionLeaseState state) {
        final var clearedLease = heldLease;
        if (clearedLease != null) {
            heldLease = null;
            evictionMark = null;
            leaseState = state;
        }
        return clearedLease;
    }

    /** The session's state at {@code now}, for the scheduler's report. */
    public SessionSnapshot snapshot(final Instant now) {
        return new SessionSnapshot(
                clientConfig.name(),
                id,
                modelName,
                mapNullable(heldLease, currentLease -> currentLease.profileRef().serverRef().name()),
                mapNullable(heldLease, currentLease -> currentLease.profileRef().serverRef().config().egress()),
                mapNullable(heldLease, currentLease -> currentLease.profileRef().profile().id()),
                mapNullable(heldLease, HeldLease::id),
                leaseState,
                leaseAge(now),
                idleTime(now),
                inFlight,
                evictPending(),
                requests,
                promptTokens,
                cachedTokens,
                completionTokens,
                costUsd
        );
    }
}
