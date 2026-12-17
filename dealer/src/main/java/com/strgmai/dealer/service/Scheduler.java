package com.strgmai.dealer.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static com.strgmai.util.Nulls.mapNullable;
import static java.lang.Integer.parseInt;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Comparator.comparing;
import static java.util.Comparator.comparingInt;
import static java.util.Comparator.reverseOrder;
import static java.util.Objects.requireNonNullElse;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.AutoTier;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.Eviction;
import com.strgmai.dealer.model.LeaseRequest;
import com.strgmai.dealer.model.LeaseRequestSnapshot;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.Session;
import com.strgmai.dealer.model.SessionSnapshot;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import com.strgmai.types.SessionRef;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The router queue, placement and eviction.
 * <ul>
 * <li>A session keeps its lease across requests (sticky) until the lease idles out or is evicted.</li>
 * <li>A session holds one lease and queues one acquisition at a time: its other requests wait for the queued one,
 * and a model switch waits for the requests in flight, so the old lease is released before the new one is acquired
 * (#64).</li>
 * <li>Dispatch places every placeable request in priority order: a request blocked on one server doesn't
 * hold up one that another server can take (D97).</li>
 * <li>Only client priority evicts (D59), between requests (D31), and not before the minimum lease time M.
 * Capacity being drained for a lease request is reserved for it, so a victim can't re-take it (D97).</li>
 * <li>{@code auto-*} sessions are placed afresh when they have no lease: local servers first, external ones
 * only for clients that allow it (D79, D96).</li>
 * </ul>
 */
@Component
public class Scheduler {
    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);
    /** A virtual model's name, {@code auto-<N>k}: a request for a profile with a context window of at least N thousand tokens. */
    private static final Pattern VIRTUAL_MODEL_NAME = Pattern.compile("auto-(\\d+)k");
    /** An {@code auto-<N>k} model that isn't one of the {@link AutoTier}s needs N thousand tokens. */
    private static final int TOKENS_PER_K = 1000;
    /** The order dispatch places lease requests in: higher client priority first, then higher request priority, then first come. */
    private static final Comparator<LeaseRequest> DISPATCH_ORDER = comparing(
            (LeaseRequest queued) -> queued.session().clientConfig().priority(),
            reverseOrder()
    )
            .thenComparing(LeaseRequest::requestPriority, reverseOrder())
            .thenComparingLong(LeaseRequest::arrivalOrder);

    private final DeckRegistry decks;
    private final DealerProperties properties;
    /**
     * Guards the scheduler's state: the sessions and every {@link Session} in them, which isn't thread-safe, the lease
     * requests, the reservations, the evictions and the arrival order. Every read and write of them holds it, so two
     * requests in one session never touch the session at the same time.
     */
    private final Object lock = new Object();
    // TODO(#109): keep the sessions, lease requests, reservations and evictions in a persistent store, so a DEALER
    // restart neither loses them nor orphans the sessions' DECK leases
    private final Map<SessionRef, Session> sessions = new LinkedHashMap<>();
    private final List<LeaseRequest> leaseRequests = new ArrayList<>();
    private final Map<String, LeaseRequest> reservations = new HashMap<>();
    private final Deque<Eviction> evictions = new ArrayDeque<>();
    private long nextArrivalOrder;

    public Scheduler(final DeckRegistry decks, final DealerProperties properties) {
        this.decks = decks;
        this.properties = properties;
    }

    /** The profiles a request may use, in preference order. */
    // TODO(#62): limit them to the DECK servers and model profiles in the client's stored configuration, instead of
    // every profile, with external servers only behind the client's external-routing flag
    List<ModelProfileRef> candidateProfiles(
            final ClientConfig clientConfig,
            final ModelName modelName
    ) {
        final var allProfileRefs = decks.profiles();
        final var virtualModelContextWindow = virtualModelContextWindow(modelName);
        if (virtualModelContextWindow.isPresent()) {
            final int minContextWindow = virtualModelContextWindow.getAsInt();
            final var localProfileRefs = allProfileRefs.stream()
                    .filter(profileRef -> !profileRef.external() && profileRef.profile().fitsContext(minContextWindow))
                    .sorted(comparingInt(profileRef -> profileRef.profile().contextWindow()))
                    .toList();
            final var externalProfileRefs = clientConfig.externalRouting()
                    ? allProfileRefs.stream()
                            .filter(profileRef -> profileRef.external() && profileRef.profile().fitsContext(minContextWindow))
                            .toList()
                    : List.<ModelProfileRef>of();
            return Stream.concat(localProfileRefs.stream(), externalProfileRefs.stream())
                    .toList();
        }
        // a client may name a profile by its id as well as by its model
        return allProfileRefs.stream()
                .filter(profileRef -> profileRef.profile().id().value().equals(modelName.value()) || profileRef.profile().modelName().equals(modelName))
                .filter(profileRef -> !profileRef.external() || clientConfig.externalRouting())
                .toList();
    }

    /**
     * The minimum context window a virtual model asks for: an {@link AutoTier}'s, or N thousand tokens for any other
     * {@code auto-<N>k}. Empty when {@code modelName} isn't a virtual model.
     */
    private static OptionalInt virtualModelContextWindow(final ModelName modelName) {
        final var virtualModelMatch = VIRTUAL_MODEL_NAME.matcher(modelName.value());
        if (!virtualModelMatch.matches()) {
            return OptionalInt.empty();
        }
        final int minContextWindow = AutoTier.ALL.stream()
                .filter(tier -> tier.modelName().equals(modelName))
                .mapToInt(AutoTier::contextWindow)
                .findFirst()
                .orElse(parseInt(virtualModelMatch.group(1)) * TOKENS_PER_K);
        return OptionalInt.of(minContextWindow);
    }

    /**
     * Blocks until the request is placed on its session's lease, or queues it for a new one. A session queues one
     * acquisition at a time (#64): a request that finds one queued waits for it, then tries again. The placement
     * counts the request in flight; {@link #endRequest} ends it, also when it's never served, so the lease can still
     * idle out or be evicted, and a retry can use it (#101). The lease may still be loading: see {@link #awaitReady}.
     */
    public RequestPlacement placeRequest(
            final ClientConfig clientConfig,
            final SessionId sessionId,
            final ModelName modelName,
            final Priority requestPriority
    ) {
        final Session session;
        synchronized (lock) {
            session = sessions.computeIfAbsent(
                    sessionKey(clientConfig, sessionId),
                    sessionRef -> new Session(clientConfig, sessionId)
            );
            session.recordRequest();
        }
        return placeRequest(session, modelName, requestPriority);
    }

    /**
     * DECK no longer has the lease {@code lostRequestPlacement} is on (#118), as {@code loss} says: the session forgets it, if it
     * still holds it, and the request is placed again, as
     * {@link #placeRequest(ClientConfig, SessionId, ModelName, Priority)} places one, without being counted again.
     * Another request that found the same loss may have placed the session on a new lease already: this one then uses
     * it. The new placement is counted in flight, beside the lost one, which its caller ends with {@link #endRequest}.
     */
    public RequestPlacement replaceLostLease(
            final RequestPlacement lostRequestPlacement,
            final LeaseLostException loss,
            final ModelName modelName,
            final Priority requestPriority
    ) {
        synchronized (lock) {
            if (lostRequestPlacement.session().clearLostLease(lostRequestPlacement.leaseId()) != null) {
                // once per lost lease, not per request on it; a DECK restart loses every session's, so no stack trace
                log.warn(
                        "{} ({}): placing {}'s requests again",
                        loss.getMessage(),
                        lossDetail(loss),
                        lostRequestPlacement.session().ref()
                );
            }
        }
        return placeRequest(lostRequestPlacement.session(), modelName, requestPriority);
    }

    /** What DECK said about a lost lease: its answer, or that it reports the lease as ended. */
    private static String lossDetail(final LeaseLostException loss) {
        final var deckAnswer = loss.getCause();
        return deckAnswer == null ? "DECK reports it as ended" : requireNonNullElse(deckAnswer.getMessage(), deckAnswer.getClass().getSimpleName());
    }

    /**
     * Places a request the session has counted: on its lease, or on a new one it queues for. See
     * {@link #placeRequest(ClientConfig, SessionId, ModelName, Priority)}.
     */
    private RequestPlacement placeRequest(
            final Session session,
            final ModelName modelName,
            final Priority requestPriority
    ) {
        while (true) {
            final LeaseRequest leaseRequest;
            // The choice below is made under the lock, so two requests can't both queue a lease request. The waiting
            // happens outside it, because the dispatch() that places a lease request later, from endRequest() or tick(),
            // needs the lock too. queuedAhead says whose lease request it is. The owner dispatches it and gets its
            // placement, already counted in flight, so the new lease can't be released or evicted before it's used;
            // only the owner cancels it. A request queued behind another's waits for it to settle, then tries again.
            final boolean queuedAhead;
            synchronized (lock) {
                if (session.queuedLeaseRequest() != null) {
                    leaseRequest = session.queuedLeaseRequest();
                    queuedAhead = true;
                } else if (session.canReuseLease(modelName)) {
                    return session.reuseLease();
                } else {
                    leaseRequest = new LeaseRequest(
                            session,
                            modelName,
                            requestPriority,
                            nextArrivalOrder++
                    );
                    leaseRequests.add(leaseRequest);
                    session.queueLeaseRequest(leaseRequest);
                    queuedAhead = false;
                }
            }
            if (!queuedAhead) {
                dispatch();
                return awaitPlacement(leaseRequest);
            }
            awaitSettled(leaseRequest);
        }
    }

    /**
     * A session's key: the reference DECK knows it by. Session ids are scoped to their client, and two clients can
     * both have a session {@code s-1}, so the key holds both.
     */
    private static SessionRef sessionKey(
            final ClientConfig clientConfig,
            final SessionId sessionId
    ) {
        return SessionRef.of(clientConfig.name(), sessionId);
    }

    /**
     * Waits for the request's own acquisition to be placed. Only this request's own thread cancels it, when interrupted,
     * and a placement never completes with a failure, so an {@link ExecutionException} is a bug, and propagates.
     */
    private RequestPlacement awaitPlacement(final LeaseRequest leaseRequest) {
        try {
            return leaseRequest.requestPlacement().get();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            cancel(leaseRequest);
            throw new LeaseUnavailableException("Interrupted while queued", exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException("A placement completed with a failure", exception);
        }
    }

    /**
     * Waits, without holding the lock, for another request's acquisition in the session to be placed or cancelled. A
     * cancelled one is expected: the next attempt then decides what this request does.
     */
    private static void awaitSettled(final LeaseRequest leaseRequest) {
        try {
            leaseRequest.requestPlacement().get();
        } catch (CancellationException exception) {
            log.debug(
                    "{}'s queued request was cancelled; the request waiting behind it tries again",
                    leaseRequest.session().ref()
            );
        } catch (ExecutionException exception) {
            throw new IllegalStateException("A placement completed with a failure", exception);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new LeaseUnavailableException("Interrupted while queued", exception);
        }
    }

    private void cancel(final LeaseRequest leaseRequest) {
        synchronized (lock) {
            leaseRequests.remove(leaseRequest);
            reservations.values()
                    .removeIf(reservingLeaseRequest -> reservingLeaseRequest == leaseRequest);
            leaseRequest.session().forgetQueuedLeaseRequest(leaseRequest);
            // wakes the requests waiting for it; a placement made just before the cancel is undone
            if (!leaseRequest.requestPlacement().cancel(false)) {
                endRequest(leaseRequest.requestPlacement().join(), 0, 0, 0);
            }
        }
    }

    /**
     * Waits for the placement's lease to be ready, asking DECK until the session knows it is. Stops when the thread is
     * interrupted: the request's client has gone. Throws {@link LeaseLostException} when DECK no longer has the lease
     * (#118): it ended it, or doesn't know it.
     */
    public void awaitReady(final RequestPlacement requestPlacement) {
        final var deadline = now()
                .plus(Duration.ofSeconds(properties.timers().readinessTimeoutSeconds()));
        while (now().isBefore(deadline)) {
            if (currentThread().isInterrupted()) {
                throw new LeaseUnavailableException(
                        "Stopped waiting for lease " + requestPlacement.leaseId() + ": interrupted"
                );
            }
            synchronized (lock) {
                if (requestPlacement.session().isReady()) {
                    return;
                }
            }
            final var lease = decks.lease(
                    requestPlacement.profileRef().serverRef(),
                    requestPlacement.leaseId()
            );
            if (lease.state() == RELEASED || lease.state() == EVICTED) {
                throw new LeaseLostException(
                        requestPlacement.profileRef().serverRef().name(),
                        requestPlacement.leaseId()
                );
            }
            if (lease.state() == READY) {
                synchronized (lock) {
                    requestPlacement.session().markReady(lease);
                }
                return;
            }
            sleep(properties.timers().readinessPollMillis());
        }
        throw new LeaseUnavailableException(
                "Lease " + requestPlacement.leaseId() + " never became ready"
        );
    }

    /** Called when a request's stream ends: accounts usage and applies a pending eviction. */
    public void endRequest(
            final RequestPlacement requestPlacement,
            final long promptTokens,
            final long cachedTokens,
            final long completionTokens
    ) {
        synchronized (lock) {
            requestPlacement.session()
                    .endRequest(
                            promptTokens,
                            cachedTokens,
                            completionTokens,
                            requestPlacement.profileRef().profile().prices()
                    );
            if (requestPlacement.session().evictionDue()) {
                evictLeaseNow(requestPlacement.session());
            }
        }
        dispatch();
    }

    private void evictLeaseNow(final Session session) {
        final var evictedLease = session.clearLeaseForEviction();
        if (evictedLease != null) {
            decks.evictLease(evictedLease.profileRef().serverRef(), evictedLease.id());
            log.info("Evicted {} from {}", session.ref(), evictedLease.profileRef().key());
        }
    }

    private boolean reservedForOther(
            final ModelProfileRef candidate,
            final LeaseRequest leaseRequest
    ) {
        return reservations.entrySet().stream()
                .filter(reservation -> reservation.getValue() != leaseRequest)
                .flatMap(reservation -> profileRefFor(reservation.getKey()).stream())
                .anyMatch(reservedProfileRef -> reservedProfileRef.key().equals(candidate.key())
                        || (reservedProfileRef.serverRef() == candidate.serverRef() && (reservedProfileRef.profile().reduces(candidate.profile().id())
                                || candidate.profile().reduces(reservedProfileRef.profile().id()))));
    }

    /** The model profile whose key is {@code profileKey}, if a DECK server still offers it. */
    private Optional<ModelProfileRef> profileRefFor(final String profileKey) {
        return decks.profiles().stream()
                .filter(profileRef -> profileRef.key().equals(profileKey))
                .findFirst();
    }

    /** Places every placeable lease request, in priority order, and starts evictions where client priority allows. */
    public void dispatch() {
        synchronized (lock) {
            // A lease request whose session still holds a lease is a model switch, or a request that came while the
            // lease was being evicted. Once the session's requests in flight end, the old lease goes first: released
            // here for a model switch, evicted by endRequest() for an eviction. So a session never holds two leases (#64).
            leaseRequests.forEach(leaseRequest -> {
                final var releasedLease = leaseRequest.session().clearLeaseForSwitch();
                if (releasedLease != null) {
                    decks.releaseLease(releasedLease.profileRef().serverRef(), releasedLease.id());
                }
            });
            leaseRequests.sort(DISPATCH_ORDER);
            final var queue = leaseRequests.iterator();
            while (queue.hasNext()) {
                final var leaseRequest = queue.next();
                final var session = leaseRequest.session();
                if (session.holdsLease()) {
                    continue;
                }
                ModelProfileRef firstBlocked = null;
                List<LeaseId> firstBlockers = null;
                boolean placed = false;
                for (final var candidate : candidateProfiles(session.clientConfig(), leaseRequest.modelName())) {
                    if (reservedForOther(candidate, leaseRequest)) {
                        continue;
                    }
                    try {
                        final var lease = decks.acquireLease(candidate, session.ref());
                        final var requestPlacement = session.placeOnLease(
                                leaseRequest,
                                candidate,
                                lease
                        );
                        queue.remove();
                        reservations.values()
                                .removeIf(
                                        reservingLeaseRequest -> reservingLeaseRequest == leaseRequest
                                );
                        leaseRequest.requestPlacement().complete(requestPlacement);
                        log.info(
                                "Placed {} on {} ({})",
                                session.ref(),
                                candidate.key(),
                                lease.state().getValue()
                        );
                        placed = true;
                        break;
                    } catch (LeaseBlockedException exception) {
                        if (firstBlocked == null) {
                            firstBlocked = candidate;
                            firstBlockers = exception.blockers();
                        }
                    } catch (Exception exception) {
                        log.warn("Lease on {} failed: {}", candidate.key(), exception.getMessage());
                    }
                }
                if (!placed && firstBlocked != null && firstBlockers != null) {
                    considerEviction(leaseRequest, firstBlocked, firstBlockers);
                }
            }
        }
    }

    private void considerEviction(
            final LeaseRequest leaseRequest,
            final ModelProfileRef target,
            final List<LeaseId> blockers
    ) {
        final var victims = blockers.stream()
                .flatMap(leaseId -> leaseHolderOf(leaseId, target.serverRef()).stream())
                .filter(leaseHolder -> outranks(leaseRequest, leaseHolder))
                .toList();
        // evicts only when every blocking lease has a holder of lower client priority than the request's
        if (victims.size() < blockers.size()) {
            return;
        }
        reservations.putIfAbsent(target.key(), leaseRequest);
        final var now = now();
        final var minLease = Duration.ofSeconds(properties.timers().minLeaseSeconds());
        victims.forEach(victim -> {
            if (victim.markEvicting(now, minLease)) {
                evictions.addLast(
                        new Eviction(
                                now,
                                victim.clientConfig().name(),
                                victim.id(),
                                target.serverRef().name(),
                                mapNullable(
                                        victim.heldLease(),
                                        victimLease -> victimLease.profileRef().profile().id()
                                ),
                                leaseRequest.session().clientConfig().name(),
                                "priority %s > %s needs %s"
                                        .formatted(
                                                leaseRequest.session().clientConfig().priority(),
                                                victim.clientConfig().priority(),
                                                target.profile().id()
                                        )
                        )
                );
                while (evictions.size() > properties.evictionHistory()) {
                    evictions.removeFirst();
                }
                log.info(
                        "Evicting {} for {} (needs {})",
                        victim.ref(),
                        leaseRequest.session().ref(),
                        target.key()
                );
                if (victim.inFlight() == 0) {
                    evictLeaseNow(victim);
                }
            }
        });
    }

    /** Whether {@code leaseRequest}'s client outranks {@code leaseHolder}'s: only a higher client priority evicts (D59). */
    private static boolean outranks(final LeaseRequest leaseRequest, final Session leaseHolder) {
        return leaseRequest.session().clientConfig().priority().compareTo(leaseHolder.clientConfig().priority()) > 0;
    }

    /** The session holding {@code leaseId} on {@code serverRef}, if any. */
    private Optional<Session> leaseHolderOf(final LeaseId leaseId, final DeckServerRef serverRef) {
        return sessions.values().stream()
                .filter(session -> session.holds(leaseId, serverRef))
                .findFirst();
    }

    /** Releases leases idle for longer than N, then re-dispatches (evictions wait for M to pass). */
    @Scheduled(fixedDelayString = "${dealer.timers.tick-millis}")
    public void tick() {
        synchronized (lock) {
            final var idle = Duration.ofSeconds(properties.timers().idleSeconds());
            final var now = now();
            // TODO(#99): close the sessions abandoned for longer than a configurable time: no lease, and no request in flight or queued
            sessions.values().forEach(session -> {
                final var releasedLease = session.clearLeaseIfIdle(now, idle);
                if (releasedLease != null) {
                    decks.releaseLease(releasedLease.profileRef().serverRef(), releasedLease.id());
                    log.info(
                            "Released idle lease of {} on {}",
                            session.ref(),
                            releasedLease.profileRef().key()
                    );
                }
            });
        }
        dispatch();
    }

    public List<LeaseRequestSnapshot> queuedLeaseRequests() {
        synchronized (lock) {
            final var now = now();
            return leaseRequests.stream()
                    .map(leaseRequest -> new LeaseRequestSnapshot(leaseRequest.session().clientConfig().name(), leaseRequest.session().id(),
                            leaseRequest.modelName(), leaseRequest.session().clientConfig().priority(), leaseRequest.requestPriority(),
                            Duration.between(leaseRequest.enqueuedAt(), now), reservedProfile(leaseRequest)))
                    .toList();
        }
    }

    /** The profile being drained for a lease request, if any. */
    private @Nullable String reservedProfile(final LeaseRequest leaseRequest) {
        return reservations.entrySet().stream()
                .filter(reservation -> reservation.getValue() == leaseRequest)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    public List<SessionSnapshot> sessions() {
        synchronized (lock) {
            final var now = now();
            return sessions.values().stream()
                    .map(session -> session.snapshot(now))
                    .toList();
        }
    }

    public List<Eviction> evictions() {
        synchronized (lock) {
            return List.copyOf(evictions);
        }
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
