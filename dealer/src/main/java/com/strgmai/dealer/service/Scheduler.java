package com.strgmai.dealer.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static java.lang.Integer.parseInt;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Comparator.comparing;
import static java.util.Comparator.comparingInt;
import static java.util.Comparator.reverseOrder;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.AutoTier;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.Eviction;
import com.strgmai.dealer.model.LeaseRequest;
import com.strgmai.dealer.model.LeaseRequestSnapshot;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestArrival;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.Session;
import com.strgmai.dealer.model.SessionSnapshot;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import com.strgmai.types.SessionRef;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <li>A session keeps its lease across requests (sticky) until the lease is evicted, or released because it's
 * idle.</li>
 * <li>A session holds one lease and queues one acquisition at a time. Its other requests wait for the queued
 * acquisition. A model switch waits for the requests in flight, so the old lease is released before the new one is
 * acquired (#64).</li>
 * <li>Dispatch places every placeable request in priority order. A request that is blocked on one server doesn't delay
 * a request that another server can take (D97).</li>
 * <li>Only client priority evicts (D59). Evictions happen between requests (D31), and not before the minimum lease time
 * M. Capacity that is being drained for a lease request is reserved for that request, so a victim can't re-take the
 * capacity (D97).</li>
 * <li>When an {@code auto-*} session has no lease, it is placed again at dispatch (D96). Local servers come first.
 * External servers come only for the clients that allow them (D79, D96).</li>
 * <li>One thread of the scheduler's own runs dispatch, and every DECK call that dispatch makes for the queued requests
 * (D434). A request's thread queues its request, wakes the dispatcher thread and waits. In the scheduler, it asks
 * DECK only whether its own lease is ready. So a client's interrupt can stop only its own request's calls, never a
 * DECK call made for another client (#571).</li>
 * </ul>
 */
@Component
public class Scheduler {
    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);
    /**
     * A virtual model's name, {@code auto-<N>k}: a request for a profile with a context window of at least N thousand
     * tokens.
     */
    private static final Pattern VIRTUAL_MODEL_NAME = Pattern.compile("auto-(\\d+)k");
    /** An {@code auto-<N>k} model that isn't one of the {@link AutoTier}s needs N thousand tokens. */
    private static final int TOKENS_PER_K = 1000;
    /**
     * The order in which dispatch places lease requests: higher client priority first, then higher request priority,
     * then the earliest arrival.
     */
    private static final Comparator<LeaseRequest> DISPATCH_ORDER = comparing(
            (LeaseRequest queued) -> queued.session().clientConfig().priority(),
            reverseOrder()
    )
            .thenComparing(LeaseRequest::requestPriority, reverseOrder())
            .thenComparingLong(queued -> queued.arrival().order());

    private final DeckRegistry decks;
    private final DealerProperties properties;
    /**
     * Guards the scheduler's state: the sessions, the lease requests, the reservations, the evictions and the arrival
     * order. It also guards every {@link Session} in the sessions, because a session isn't thread-safe. Every read and
     * write of the state holds the lock, so two requests in one session never touch the session at the same time.
     */
    private final Object lock = new Object();
    // TODO(#109): keep the sessions, lease requests, reservations and evictions in a persistent store. A DEALER restart
    // then doesn't lose them, and doesn't leave the sessions' DECK leases without an owner
    private final Map<SessionRef, Session> sessions = new LinkedHashMap<>();
    private final List<LeaseRequest> leaseRequests = new ArrayList<>();
    private final Map<String, LeaseRequest> reservations = new HashMap<>();
    private final Deque<Eviction> evictions = new ArrayDeque<>();
    private long nextArrivalOrder;
    /**
     * The executor whose one thread runs {@link #dispatch()} (D434). No client can interrupt that thread. It's a
     * platform thread, because {@code dispatch()} calls DECK inside the scheduler's lock. On JDK 21, a virtual thread
     * blocked inside {@code synchronized} pins its carrier (JEP 444). It's a daemon, so a scheduler that is never
     * closed doesn't keep the JVM running.
     */
    private final ExecutorService dispatcherExecutor = Executors.newSingleThreadExecutor(
            Thread.ofPlatform()
                    .name("dealer-dispatcher")
                    .daemon(true)
                    .factory()
    );
    /** Whether a dispatch is due and hasn't started yet. Several wakes before it starts make one dispatch. */
    private final AtomicBoolean dispatchDue = new AtomicBoolean();

    /** How a lease request's wait ended, which the log of a cleared eviction mark names. */
    private enum LeaseRequestOutcome {
        CANCELLED,
        PLACED;

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public Scheduler(final DeckRegistry decks, final DealerProperties properties) {
        this.decks = decks;
        this.properties = properties;
    }

    /**
     * Stops the dispatcher thread. A dispatch already running finishes, and may still place the requests that it
     * hasn't reached. A dispatch asked for but not started takes no lease.
     */
    @PreDestroy
    public void close() {
        dispatcherExecutor.close();
    }

    /**
     * Asks the dispatcher thread to run {@link #dispatch()} once more. A request's thread calls it instead of
     * dispatching itself. So the DECK calls that dispatch makes for other requests never run on a thread that a client
     * interrupts (#571).
     */
    private void wakeDispatcher() {
        if (dispatchDue.compareAndSet(false, true)) {
            try {
                dispatcherExecutor.execute(this::runDueDispatch);
            } catch (RejectedExecutionException exception) {
                // the scheduler is closed, so nothing is dispatched any more
                log.debug("Not dispatching: the scheduler is closed");
            }
        }
    }

    /**
     * Runs the dispatch that is due, on the dispatcher thread, unless the scheduler has closed. A failed dispatch is
     * logged, and the thread waits for the next wake.
     */
    private void runDueDispatch() {
        dispatchDue.set(false);
        // close() shuts the executor down before it waits, so a dispatch that starts after close() sees it here
        if (dispatcherExecutor.isShutdown()) {
            log.debug("Not dispatching: the scheduler is closed");
            return;
        }
        try {
            dispatch();
        } catch (RuntimeException exception) {
            log.error("Dispatch failed; the next wake dispatches again", exception);
        }
    }

    /**
     * The profiles that a request may use, in preference order. A profile on an external server is included only if
     * the client's external-routing flag is on, and the session isn't {@code insideOnly} (D384).
     */
    // TODO(#62): limit them to the DECK servers and model profiles in the client's stored configuration. Today they're
    // every profile
    List<ModelProfileRef> candidateProfiles(
            final ClientConfig clientConfig,
            final boolean insideOnly,
            final ModelName modelName
    ) {
        final var allProfileRefs = decks.profiles();
        final boolean mayUseExternalProfiles = clientConfig.externalRouting() && !insideOnly;
        final var virtualModelContextWindow = virtualModelContextWindow(modelName);
        if (virtualModelContextWindow.isPresent()) {
            final int minContextWindow = virtualModelContextWindow.getAsInt();
            final var localProfileRefs = allProfileRefs.stream()
                    .filter(profileRef -> !profileRef.external() && profileRef.profile().fitsContext(minContextWindow))
                    .sorted(comparingInt(profileRef -> profileRef.profile().contextWindow()))
                    .toList();
            final var externalProfileRefs = mayUseExternalProfiles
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
                .filter(profileRef -> !profileRef.external() || mayUseExternalProfiles)
                .toList();
    }

    /**
     * The minimum context window that a virtual model asks for: an {@link AutoTier}'s context window, or N thousand
     * tokens for any other {@code auto-<N>k}. Empty when {@code modelName} isn't a virtual model.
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
     * Blocks until the request is placed on its session's lease, or queues the request for a new lease. A session
     * queues one acquisition at a time (#64): a request that finds one queued waits for it, then tries again.
     * <p>
     * The placement counts the request in flight. {@link #endRequest} ends the request, even when the request is never
     * served. So the lease can still be evicted, or released because it's idle. A retry can also use the lease
     * (#101). The lease may still be loading: see {@link #awaitReady}.
     */
    public RequestPlacement placeRequest(
            final ClientConfig clientConfig,
            final SessionId sessionId,
            final ModelName modelName,
            final Priority requestPriority
    ) {
        final Session session;
        final RequestArrival arrival;
        synchronized (lock) {
            session = sessions.computeIfAbsent(
                    sessionKey(clientConfig, sessionId),
                    sessionRef -> openSession(clientConfig, sessionId)
            );
            session.recordRequest();
            session.addRequestBeingPlaced();
            arrival = new RequestArrival(nextArrivalOrder++, now());
        }
        // the session counts the request as being placed until here, so the tick can't end the session while the
        // request waits outside the lock (#606)
        try {
            return placeRequest(session, modelName, requestPriority, arrival);
        } finally {
            synchronized (lock) {
                session.removeRequestBeingPlaced();
            }
        }
    }

    /**
     * A new session. DEALER logs one with an id that it made. An agent set up without {@code X-Session-Id} gets a new
     * session for every request, so the log shows it (D435).
     */
    private static Session openSession(final ClientConfig clientConfig, final SessionId sessionId) {
        final var session = new Session(clientConfig, sessionId);
        if (session.insideOnly()) {
            log.info(
                    "Opened session {} with an id that DEALER made, which stays inside",
                    session.ref()
            );
        }
        return session;
    }

    /**
     * DECK no longer has the lease that {@code lostRequestPlacement} is on (#118), as {@code loss} says. If the session
     * still holds that lease, the session forgets it. Either way, the request is placed again in the same way as
     * {@link #placeRequest(ClientConfig, SessionId, ModelName, Priority)} places a request. It isn't counted again,
     * and it keeps its arrival, so it keeps its place in the queue (#573).
     * Another request that found the same loss may have placed the session on a new lease already: this request then
     * uses that lease. The new placement is counted in flight beside the lost one, which this method's caller ends with
     * {@link #endRequest}.
     */
    public RequestPlacement replaceLostLease(
            final RequestPlacement lostRequestPlacement,
            final LeaseLostException loss,
            final ModelName modelName,
            final Priority requestPriority
    ) {
        final var session = lostRequestPlacement.session();
        synchronized (lock) {
            // the request's client left, and the tick ended the session: a lease queued now would have no session
            // that the tick visits (#612's review)
            if (sessions.get(session.ref()) != session) {
                throw new LeaseUnavailableException(
                        "Session " + session.ref() + " ended before its request was placed again"
                );
            }
            session.addRequestBeingPlaced();
            if (session.clearLostLease(lostRequestPlacement.leaseId()) != null) {
                // once per lost lease, not per request on it. A DECK restart loses every session's lease, so the
                // warning has no stack trace
                log.warn(
                        "{} ({}): placing {}'s requests again",
                        loss.getMessage(),
                        lossDetail(loss),
                        session.ref()
                );
            }
        }
        try {
            return placeRequest(
                    session,
                    modelName,
                    requestPriority,
                    lostRequestPlacement.arrival()
            );
        } finally {
            synchronized (lock) {
                session.removeRequestBeingPlaced();
            }
        }
    }

    /** What DECK said about a lost lease: its answer, or that it reports the lease as ended. */
    private static String lossDetail(final LeaseLostException loss) {
        final var deckAnswer = loss.getCause();
        return deckAnswer == null ? "DECK reports it as ended" : requireNonNullElse(deckAnswer.getMessage(), deckAnswer.getClass().getSimpleName());
    }

    /**
     * Places a request that the session has counted: on the session's lease, or on a new lease that the session queues
     * for. See {@link #placeRequest(ClientConfig, SessionId, ModelName, Priority)}. After the lease request that it
     * waited for is cancelled, a request queues again and keeps its {@code arrival} (#573).
     */
    private RequestPlacement placeRequest(
            final Session session,
            final ModelName modelName,
            final Priority requestPriority,
            final RequestArrival arrival
    ) {
        while (true) {
            final LeaseRequest leaseRequest;
            // The choice below is made under the lock, so two requests can't both queue a lease request. The waiting
            // happens outside the lock, because the dispatch() call that later places a lease request needs the lock
            // too. That call runs on the dispatcher thread, which this request wakes (D434).
            //
            // queuedAhead says whose lease request it is. The owner wakes the dispatcher thread, which places the
            // lease request. The owner then gets its placement, which is already counted in flight. So the new lease
            // can't be released or evicted before it's used. Only the owner cancels the lease request. A request
            // queued behind another request's lease request waits for it to settle, then tries again.
            final boolean queuedAhead;
            synchronized (lock) {
                if (session.queuedLeaseRequest() != null) {
                    leaseRequest = session.queuedLeaseRequest();
                    queuedAhead = true;
                } else if (session.canReuseLease(modelName)) {
                    return session.reuseLease(arrival);
                } else {
                    leaseRequest = new LeaseRequest(session, modelName, requestPriority, arrival);
                    leaseRequests.add(leaseRequest);
                    session.queueLeaseRequest(leaseRequest);
                    queuedAhead = false;
                }
            }
            if (!queuedAhead) {
                wakeDispatcher();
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
     * Waits for the request's own acquisition to be placed. Only this request's own thread cancels the acquisition,
     * when the thread is interrupted: its stream has ended, because the client left or the stream's time limit passed
     * (D431). A placement never completes with a failure, so an {@link ExecutionException} is a bug, and propagates.
     */
    private RequestPlacement awaitPlacement(final LeaseRequest leaseRequest) {
        try {
            return leaseRequest.requestPlacement().get();
        } catch (InterruptedException exception) {
            log.info(
                    "{}'s queued request is cancelled: its stream ended while it waited",
                    leaseRequest.session().ref()
            );
            // the flag goes back after cancel(), so nothing that cancel() calls sees an interrupt meant for this wait
            try {
                cancel(leaseRequest);
            } finally {
                currentThread().interrupt();
            }
            throw new LeaseUnavailableException("Interrupted while queued", exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException("A placement completed with a failure", exception);
        }
    }

    /**
     * Waits for another request's acquisition in the session to be placed or cancelled, without holding the lock. A
     * cancelled acquisition is expected: the next attempt then decides what this request does.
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
            // wakes the requests waiting for the lease request; a placement made just before the cancel is undone
            if (!leaseRequest.requestPlacement().cancel(false)) {
                endRequest(leaseRequest.requestPlacement().join(), 0, 0, 0);
            }
            unmarkEvictions(leaseRequest, LeaseRequestOutcome.CANCELLED);
        }
    }

    /**
     * Waits for the placement's lease to be ready, asking DECK until the session knows that the lease is ready. Stops
     * when the thread is interrupted: the request's client has gone. Throws {@link LeaseLostException} when DECK no
     * longer has the lease (#118): DECK ended the lease, or doesn't know it.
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

    /**
     * Called when a request's stream ends: accounts usage, and wakes the dispatcher thread, which applies a pending
     * eviction.
     * It makes no DECK call, so it may run on a thread that the request's client interrupted (#571).
     */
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
        }
        wakeDispatcher();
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

    /**
     * Applies the evictions that are due, places every placeable lease request in priority order, and starts evictions
     * where client priority allows. It runs on the dispatcher thread; a test may call it directly. The evictions come
     * first, so a session gives up its old lease before the dispatch places a request on another.
     */
    void dispatch() {
        synchronized (lock) {
            // A marked lease is evicted once its session's requests in flight end (D31). endRequest() then wakes the
            // dispatcher, so the eviction's DECK call is made here, on the dispatcher thread (#571).
            sessions.values().stream()
                    .filter(Session::evictionDue)
                    .forEach(this::evictLeaseNow);
            // A lease request whose session still holds a lease is a model switch, or a request that came while the
            // lease was being evicted. Once the session's requests in flight end, the old lease goes first: released
            // here for a model switch, evicted in the pass above for an eviction. So a session never holds two leases
            // (#64). A request for the lease's model may have come while the lease was marked. Once the mark is
            // cleared, the request keeps the lease: the placement below puts it on the lease (#572).
            leaseRequests.forEach(leaseRequest -> {
                final var session = leaseRequest.session();
                if (!session.canReuseLease(leaseRequest.modelName())) {
                    final var releasedLease = session.clearLeaseForSwitch();
                    if (releasedLease != null) {
                        decks.releaseLease(
                                releasedLease.profileRef().serverRef(),
                                releasedLease.id()
                        );
                    }
                }
            });
            leaseRequests.sort(DISPATCH_ORDER);
            final var queue = leaseRequests.iterator();
            while (queue.hasNext()) {
                final var leaseRequest = queue.next();
                final var session = leaseRequest.session();
                if (session.holdsLease()) {
                    if (session.canReuseLease(leaseRequest.modelName())) {
                        queue.remove();
                        session.forgetQueuedLeaseRequest(leaseRequest);
                        leaseRequest.requestPlacement()
                                .complete(session.reuseLease(leaseRequest.arrival()));
                        log.info(
                                "Placed {} on its own lease, whose eviction mark was cleared",
                                session.ref()
                        );
                    }
                    continue;
                }
                ModelProfileRef firstBlocked = null;
                List<LeaseId> firstBlockers = null;
                boolean placed = false;
                final var candidates = candidateProfiles(
                        session.clientConfig(),
                        session.insideOnly(),
                        leaseRequest.modelName()
                );
                for (final var candidate : candidates) {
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
                        unmarkEvictions(leaseRequest, LeaseRequestOutcome.PLACED);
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
                    } catch (DeckUnreachableException exception) {
                        // DeckRegistry logs the server's outage once, so each failed or skipped try is routine (#463)
                        log.debug(
                                "Lease on {} failed: {}",
                                candidate.key(),
                                exception.getMessage()
                        );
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
        // evicts only when every blocking lease has a holder, and each holder's client priority is lower than the
        // request's client's priority
        if (victims.size() < blockers.size()) {
            return;
        }
        reservations.putIfAbsent(target.key(), leaseRequest);
        final var now = now();
        final var minLease = Duration.ofSeconds(properties.timers().minLeaseSeconds());
        victims.forEach(victim -> {
            final var victimLease = requireNonNull(
                    victim.heldLease(),
                    "leaseHolderOf found the session that holds the blocking lease"
            );
            final var eviction = new Eviction(
                    now,
                    victim.clientConfig().name(),
                    victim.id(),
                    target.serverRef().name(),
                    victimLease.profileRef().profile().id(),
                    leaseRequest.session().clientConfig().name(),
                    "priority %s > %s needs %s"
                            .formatted(
                                    leaseRequest.session().clientConfig().priority(),
                                    victim.clientConfig().priority(),
                                    target.profile().id()
                            )
            );
            if (victim.markEvicting(now, minLease, leaseRequest, eviction)) {
                evictions.addLast(eviction);
                while (evictions.size() > properties.evictionHistory()) {
                    evictions.removeFirst();
                }
                log.info(
                        "Evicting {} for {} (needs {})",
                        victim.ref(),
                        leaseRequest.session().ref(),
                        target.key()
                );
                if (victim.evictionDue()) {
                    evictLeaseNow(victim);
                }
            }
        });
    }

    /**
     * Clears the eviction marks that {@code leaseRequest} made, and their entries in the history. The request no
     * longer needs their room: it was cancelled, or placed (#572). A mark on a lease that has ended went with the
     * lease. Then wakes the dispatcher thread, so that a request that still outranks a victim marks it again. Until
     * that dispatch runs, the victim's own new request may take the lease, and the next eviction then waits for it too.
     */
    private void unmarkEvictions(
            final LeaseRequest leaseRequest,
            final LeaseRequestOutcome outcome
    ) {
        final var markedSessions = sessions.values().stream()
                .filter(session -> session.isMarkedFor(leaseRequest))
                .toList();
        markedSessions.forEach(session -> {
            final var withdrawnEviction = session.unmarkEvicting();
            evictions.removeIf(eviction -> eviction == withdrawnEviction);
            log.info(
                    "No longer evicting {}: {}'s request was {}",
                    session.ref(),
                    leaseRequest.session().ref(),
                    outcome
            );
        });
        if (!markedSessions.isEmpty()) {
            wakeDispatcher();
        }
    }

    /**
     * Whether {@code leaseRequest}'s client outranks {@code leaseHolder}'s client: only a higher client priority evicts
     * (D59).
     */
    private static boolean outranks(final LeaseRequest leaseRequest, final Session leaseHolder) {
        return leaseRequest.session().clientConfig().priority().compareTo(leaseHolder.clientConfig().priority()) > 0;
    }

    /** The session holding {@code leaseId} on {@code serverRef}, if any. */
    private Optional<Session> leaseHolderOf(final LeaseId leaseId, final DeckServerRef serverRef) {
        return sessions.values().stream()
                .filter(session -> session.holds(leaseId, serverRef))
                .findFirst();
    }

    /**
     * Releases leases idle for longer than N, and ends the sessions idle for longer than the session idle time (#99,
     * #606). Then it wakes the dispatcher thread (evictions wait for M to pass). It runs on Spring's scheduling thread,
     * which no client can interrupt.
     */
    @Scheduled(fixedDelayString = "${dealer.timers.tick-millis}")
    public void tick() {
        tick(now());
    }

    /** The tick at {@code now}, which a test passes instead of waiting for it. */
    void tick(final Instant now) {
        synchronized (lock) {
            final var idle = Duration.ofSeconds(properties.timers().idleSeconds());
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
            endIdleSessions(now);
        }
        wakeDispatcher();
    }

    /**
     * Ends each session that {@link Session#canEnd} allows. A later request with an ended session's id opens a new
     * session. The log keeps the ended session's usage, which DEALER keeps nowhere else until usage records (#114).
     */
    private void endIdleSessions(final Instant now) {
        final var sessionIdle = Duration.ofSeconds(properties.timers().sessionIdleSeconds());
        final var idleSessions = sessions.values().stream()
                .filter(session -> session.canEnd(now, sessionIdle))
                .toList();
        idleSessions.forEach(session -> {
            sessions.remove(session.ref());
            final var endedSessionSnapshot = session.snapshot(now);
            // TODO(#104): log the cost as an amount with its own currency
            log.info(
                    "Ended idle session {} after {} requests, {} prompt tokens ({} cached), "
                            + "{} completion tokens, {} USD",
                    session.ref(),
                    endedSessionSnapshot.requests(),
                    endedSessionSnapshot.promptTokens(),
                    endedSessionSnapshot.cachedTokens(),
                    endedSessionSnapshot.completionTokens(),
                    endedSessionSnapshot.costUsd()
            );
        });
    }

    public List<LeaseRequestSnapshot> queuedLeaseRequests() {
        synchronized (lock) {
            final var now = now();
            return leaseRequests.stream()
                    .map(leaseRequest -> new LeaseRequestSnapshot(
                            leaseRequest.session().clientConfig().name(),
                            leaseRequest.session().id(),
                            leaseRequest.modelName(),
                            leaseRequest.session().clientConfig().priority(),
                            leaseRequest.requestPriority(),
                            Duration.between(leaseRequest.arrival().at(), now),
                            reservedProfile(leaseRequest)
                    ))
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
