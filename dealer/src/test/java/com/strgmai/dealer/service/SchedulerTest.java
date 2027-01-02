package com.strgmai.dealer.service;

import static com.strgmai.types.Priority.DEFAULT_REQUEST;
import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static com.strgmai.dealer.DealerFixtures.AGENT_B;
import static com.strgmai.dealer.DealerFixtures.LARGE;
import static com.strgmai.dealer.DealerFixtures.PRICES;
import static com.strgmai.dealer.DealerFixtures.QWEN;
import static com.strgmai.dealer.DealerFixtures.SMALL_A;
import static com.strgmai.dealer.DealerFixtures.SMALL_B;
import static com.strgmai.dealer.DealerFixtures.STUB;
import static com.strgmai.dealer.DealerFixtures.VIP;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTED;
import static com.strgmai.dealer.api.model.SessionLeaseState.EVICTING;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOADING;
import static com.strgmai.dealer.api.model.SessionLeaseState.LOST;
import static com.strgmai.dealer.api.model.SessionLeaseState.READY;
import static com.strgmai.dealer.api.model.SessionLeaseState.RELEASED_IDLE;
import static com.strgmai.deck.api.model.LeaseState.RELEASED;
import static java.lang.Thread.State.TIMED_WAITING;
import static java.lang.Thread.State.WAITING;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.config.DealerProperties.DeckServerConfig;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.Eviction;
import com.strgmai.dealer.model.LeaseRequestSnapshot;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.Session;
import com.strgmai.dealer.model.SessionSnapshot;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.deck.client.model.DeckProfile;
import com.strgmai.types.ApiKey;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The scheduler, with a stand-in for DECK. The tests cover which profiles a request may use, and how the request is
 * placed on a lease or queued. They also cover how a higher-priority client evicts, how idle leases are released, and
 * what the scheduler reports. The tests use no real time, only short timers.
 */
// 3 s: three times the slowest test (a one-second readiness timeout). It's also under PIT's own timeout for a test
// (1.25 times its normal time plus 4 s). Suppose a mutant breaks a dispatch or an eviction, and leaves a request
// waiting forever. The request's thread is then interrupted, and the request fails its test here. So PIT doesn't mark
// the mutant as timed out, and doesn't start a new JVM for the next mutant
@Timeout(3)
@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class SchedulerTest {
    private static final ModelName SMALL_A_MODEL = new ModelName("small-a");
    /** The session idle time in the tests' properties: the domain model's 24 hours. */
    private static final Duration SESSION_IDLE = Duration.ofSeconds(86400);
    private static final ModelName LARGE_MODEL = new ModelName("large");
    private static final Instant LONG_AGO = now().minusSeconds(3600);
    /**
     * How long a test waits for what normally takes milliseconds. The wait is shorter than the class's timeout. So a
     * wait that fails ends the test itself, before the timeout's interrupt can arrive in the middle of the test.
     */
    private static final Duration WAIT = Duration.ofSeconds(2);
    /**
     * How often a wait checks its condition. At Awaitility's default of 100 ms, each wait lasted at least a tenth of a
     * second. PIT pays for that time again for every mutant that it runs the test against.
     */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(5);
    /** Twice the polls that a one-second readiness timeout allows at the test's 5 ms interval. */
    private static final int MAX_POLLS_IN_A_SECOND = 400;

    private final DeckRegistry decks = mock(DeckRegistry.class);
    private Scheduler scheduler = scheduler(1, 10, 1);

    SchedulerTest() {
        when(decks.profiles()).thenReturn(List.of(SMALL_A, SMALL_B, LARGE, QWEN));
    }

    // the class's timeout doesn't cover a lifecycle method, and close() waits for a running dispatch
    @Timeout(3)
    @AfterEach
    void closeTheScheduler() {
        scheduler.close();
    }

    private Scheduler scheduler(
            final int readinessTimeoutSeconds,
            final int minLeaseSeconds,
            final int evictionHistory
    ) {
        return new Scheduler(
                decks,
                properties(readinessTimeoutSeconds, minLeaseSeconds, evictionHistory)
        );
    }

    private static DealerProperties properties(
            final int readinessTimeoutSeconds,
            final int minLeaseSeconds,
            final int evictionHistory
    ) {
        return new DealerProperties(
                new ApiKey("metrics-key-of-at-least-32-characters"),
                new Timers(
                        minLeaseSeconds,
                        10,
                        readinessTimeoutSeconds,
                        5,
                        500,
                        1000,
                        5,
                        1000,
                        30000,
                        86400
                ),
                new Timeouts(5, 10, 5, 300, 5),
                evictionHistory,
                List.of(AGENT_A, AGENT_B, VIP),
                List.of()
        );
    }

    private static DeckLease ready(final String leaseId) {
        return new DeckLease(new LeaseId(leaseId), LeaseState.READY, LONG_AGO);
    }

    private static SessionRef ref(final ClientConfig clientConfig, final String sessionId) {
        return SessionRef.of(clientConfig.name(), new SessionId(sessionId));
    }

    private RequestPlacement placeRequest(
            final ClientConfig clientConfig,
            final String sessionId,
            final ModelName modelName
    ) {
        return scheduler.placeRequest(
                clientConfig,
                new SessionId(sessionId),
                modelName,
                Priority.DEFAULT_REQUEST
        );
    }

    private SessionSnapshot session(final ClientConfig clientConfig, final String sessionId) {
        return scheduler.sessions().stream()
                .filter(session -> session.clientName().equals(clientConfig.name()) && session.sessionId().value().equals(sessionId))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Stubs DECK's lease call for {@code sessionRef} on {@code profileRef}. Its first try is blocked, so the request
     * queues. A later try from an interrupted thread fails, as the JDK's sockets do on a virtual thread. Any other try
     * grants {@code leaseId}. Counts the tries.
     */
    private AtomicInteger stubLeaseCallFailingWhenInterrupted(
            final ModelProfileRef profileRef,
            final SessionRef sessionRef,
            final String leaseId
    ) throws LeaseBlockedException {
        final var tries = new AtomicInteger();
        when(decks.acquireLease(profileRef, sessionRef)).thenAnswer(invocation -> {
            if (tries.getAndIncrement() == 0) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-other")));
            }
            if (currentThread().isInterrupted()) {
                throw new DeckUnreachableException("Closed by interrupt");
            }
            return ready(leaseId);
        });
        return tries;
    }

    /** Waits up to {@link #WAIT} for the assertion to hold, checking it every {@link #POLL_INTERVAL}. */
    private static void awaitAsserted(final ThrowingRunnable assertion) {
        await().atMost(WAIT).pollInterval(POLL_INTERVAL).untilAsserted(assertion);
    }

    @Test
    void aClientNamesAProfileByItsIdOrItsModelAndOnlyReachesExternalOnesWhenAllowed() {
        assertThat(scheduler.candidateProfiles(AGENT_A, false, SMALL_A_MODEL))
                .containsExactly(SMALL_A);
        assertThat(scheduler.candidateProfiles(AGENT_A, false, new ModelName("stub/small-a")))
                .containsExactly(SMALL_A);
        assertThat(scheduler.candidateProfiles(AGENT_A, false, new ModelName("nebius/Qwen3")))
                .containsExactly(QWEN);
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("nebius/Qwen3")))
                .isEmpty();
        assertThat(scheduler.candidateProfiles(AGENT_A, false, new ModelName("none"))).isEmpty();
    }

    /**
     * A session that stays inside gets no external profile, though its client may run outside. DEALER doesn't know the
     * conversation's history (D384, #606).
     */
    @Test
    void aSessionThatStaysInsideGetsNoExternalProfile() {
        assertThat(scheduler.candidateProfiles(AGENT_A, true, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, SMALL_B, LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_A, true, new ModelName("nebius/Qwen3")))
                .isEmpty();
        assertThat(scheduler.candidateProfiles(AGENT_A, true, SMALL_A_MODEL))
                .containsExactly(SMALL_A);
    }

    /**
     * The tick ends a session idle for longer than the session idle time, with nothing running. Here one tick releases
     * the idle lease and ends the session. Until then, the session stays. The end logs the session's usage, and a later
     * request with its id opens a new session (#99, #606).
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aTickEndsASessionIdleForLongerThanTheSessionIdleTime(
            final CapturedOutput output
    ) throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var requestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(session(AGENT_A, "s-1").inFlight())
                .as("a request in flight keeps its session")
                .isEqualTo(1);
        scheduler.endRequest(requestPlacement, 1000, 200, 500);
        scheduler.tick(now().plusSeconds(60));
        verify(decks).releaseLease(SMALL_A.serverRef(), new LeaseId("lease-1"));
        assertThat(session(AGENT_A, "s-1").leaseState())
                .as("idle below the session idle time: the lease goes, the session stays")
                .isEqualTo(RELEASED_IDLE);
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(scheduler.sessions()).isEmpty();
        assertThat(output.getOut()).contains(
                "Ended idle session agent-a/s-1 after 1 requests, 1000 prompt tokens (200 cached), "
                        + "500 completion tokens"
        );
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-2"));
        placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        assertThat(session(AGENT_A, "s-1").requests())
                .as("a new session under the same id")
                .isEqualTo(1);
    }

    /**
     * A session with an id that DEALER made waits for the boards, however busy they are. It never takes an external
     * profile, though its client may run outside. DEALER logs the session when it opens it (D384, D435, #612's review).
     * Once the waiting request is interrupted, nothing of it is being placed, so the session can end.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSessionWithAnIdThatDealerMadeWaitsForTheBoards(
            final CapturedOutput output
    ) throws Exception {
        final var dealersSessionId = Session.newDealerSessionId(now());
        final var busy = new LeaseBlockedException(List.of(new LeaseId("lease-0")));
        when(decks.acquireLease(eq(SMALL_A), any())).thenThrow(busy);
        when(decks.acquireLease(eq(SMALL_B), any())).thenThrow(busy);
        when(decks.acquireLease(eq(LARGE), any())).thenThrow(busy);
        when(decks.acquireLease(eq(QWEN), any())).thenReturn(ready("lease-outside"));
        final var queued = Thread.ofVirtual().start(() -> {
            try {
                scheduler.placeRequest(
                        AGENT_A,
                        dealersSessionId,
                        new ModelName("auto-32k"),
                        DEFAULT_REQUEST
                );
            } catch (RuntimeException exception) {
                // the interrupt below ends the wait
            }
        });
        awaitAsserted(() -> {
            verify(decks, atLeastOnce()).acquireLease(eq(LARGE), any());
            assertThat(scheduler.queuedLeaseRequests()).hasSize(1);
        });
        verify(decks, never()).acquireLease(eq(QWEN), any());
        assertThat(output.getOut()).contains(
                "Opened session agent-a/%s with an id that DEALER made, which stays inside"
                        .formatted(dealersSessionId)
        );
        queued.interrupt();
        assertThat(queued.join(WAIT)).isTrue();
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(scheduler.sessions()).isEmpty();
    }

    /**
     * A lost lease's request isn't placed again once its client has left and the tick has ended its session. A lease
     * queued then would belong to no session that the tick visits (#612's review).
     */
    @Test
    void aLostLeasesRequestIsntPlacedAgainForAnEndedSession() throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var lostRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        scheduler.endRequest(lostRequestPlacement, 0, 0, 0);
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(scheduler.sessions()).isEmpty();
        final var loss = new LeaseLostException(STUB.name(), new LeaseId("lease-1"));
        assertThatThrownBy(
                () -> scheduler.replaceLostLease(
                        lostRequestPlacement,
                        loss,
                        SMALL_A_MODEL,
                        DEFAULT_REQUEST
                )
        )
                .isInstanceOf(LeaseUnavailableException.class)
                .hasMessage("Session agent-a/s-1 ended before its request was placed again");
        assertThat(scheduler.queuedLeaseRequests()).isEmpty();
    }

    /**
     * A virtual model asks for a context window: local profiles that fit, smallest first, then external ones if
     * allowed.
     */
    @Test
    void aVirtualModelIsEveryProfileWithAContextWindowLargeEnough() {
        assertThat(scheduler.candidateProfiles(AGENT_A, false, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, SMALL_B, LARGE, QWEN);
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, SMALL_B, LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("auto-128k")))
                .containsExactly(LARGE);
        // not a tier: N thousand tokens
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("auto-100k")))
                .containsExactly(LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_A, false, new ModelName("auto-200k")))
                .containsExactly(QWEN);
    }

    @Test
    void aSessionsFirstRequestGetsALeaseAndItsNextOnesReuseIt() throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var first = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        assertThat(first.profileRef()).isEqualTo(SMALL_A);
        assertThat(first.leaseId()).isEqualTo(new LeaseId("lease-1"));
        final var second = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        assertThat(second.leaseId()).isEqualTo(new LeaseId("lease-1"));
        verify(decks, times(1)).acquireLease(any(), any());
        final var snapshot = session(AGENT_A, "s-1");
        assertThat(snapshot.inFlight()).isEqualTo(2);
        assertThat(snapshot.requests()).isEqualTo(2);
        assertThat(snapshot.leaseState()).isEqualTo(READY);
    }

    /** When a profile is blocked or failing, the next candidate takes its place. */
    @Test
    void aRequestTriesTheNextCandidateWhenOneIsBlockedOrFails() throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-0"))));
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-1")))
                .thenThrow(new IllegalStateException("DECK said no"));
        when(decks.acquireLease(LARGE, ref(AGENT_B, "s-1"))).thenReturn(ready("lease-2"));
        assertThat(placeRequest(AGENT_B, "s-1", new ModelName("auto-32k")).profileRef())
                .isEqualTo(LARGE);
    }

    /**
     * A lease call to a server out of reach is routine. DeckRegistry logs the server's outage once, so dispatch logs
     * each try at debug (#463). Any other failure is still a warning.
     */
    @Test
    void aLeaseCallToAServerOutOfReachIsntAWarning(
            final CapturedOutput output
    ) throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-1")))
                .thenThrow(new DeckUnreachableException("DECK server stub unreachable"));
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-1")))
                .thenThrow(new IllegalStateException("DECK said no"));
        when(decks.acquireLease(LARGE, ref(AGENT_B, "s-1"))).thenReturn(ready("lease-2"));
        assertThat(placeRequest(AGENT_B, "s-1", new ModelName("auto-32k")).profileRef())
                .isEqualTo(LARGE);
        assertThat(output.getOut().lines())
                .filteredOn(line -> line.contains("Lease on " + SMALL_A.key() + " failed"))
                .noneMatch(line -> line.contains("WARN"));
        assertThat(output.getOut().lines())
                .anyMatch(line -> line.contains("WARN")
                        && line.contains("Lease on " + SMALL_B.key() + " failed: DECK said no"));
    }

    /**
     * Suppose nothing is placeable, and there's no client to outrank. Then the request waits in the queue until a
     * dispatch can place it. The scheduler's tick dispatches, so the request is placed without another request arriving
     * or ending.
     */
    @Test
    void aRequestThatCantBePlacedWaitsInTheQueueUntilItCan() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-0"))))
                .thenReturn(ready("lease-3"));
        try (var executor = new InterruptingExecutor()) {
            final var queued = executor.submit(() -> placeRequest(AGENT_B, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var queuedRequest = scheduler.queuedLeaseRequests().getFirst();
            assertThat(queuedRequest.clientName()).isEqualTo(AGENT_B.name());
            assertThat(queuedRequest.modelName()).isEqualTo(SMALL_A_MODEL);
            assertThat(queuedRequest.reservedProfile()).isNull();
            assertThat(queued.isDone()).isFalse();
            // A wake before the dispatcher's run starts joins that run. So the tick waits for the refused lease call.
            // The dispatcher has then reset its flag, and the tick's wake starts a run of its own (#585)
            awaitAsserted(() -> verify(decks).acquireLease(SMALL_A, ref(AGENT_B, "s-1")));
            scheduler.tick();
            assertThat(queued.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-3"));
            assertThat(scheduler.queuedLeaseRequests()).isEmpty();
        }
        assertThat(scheduler.evictions()).isEmpty();
    }

    /**
     * Dispatch places the queue by client priority, then in the order that the requests arrived. A higher priority that
     * arrives later goes first. Of two requests with equal priority, the one that arrived first goes first.
     */
    @Test
    void theQueueIsPlacedByClientPriorityThenByArrival() throws Exception {
        final var freeLeases = new AtomicInteger();
        // only the test's own dispatches take a free lease. A dispatch that a request's wake starts on the dispatcher
        // thread then can't give it to the wrong request. Mockito answers on the thread that calls the mock
        final var testThread = currentThread();
        when(decks.acquireLease(eq(SMALL_A), any(SessionRef.class))).thenAnswer(invocation -> {
            if (currentThread() != testThread || freeLeases.getAndDecrement() <= 0) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-0")));
            }
            return ready("lease-1");
        });
        try (var executor = new InterruptingExecutor()) {
            final var agentA = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            executor.submit(() -> placeRequest(AGENT_B, "s-2", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            final var vip = executor.submit(() -> placeRequest(VIP, "v-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(3));
            freeLeases.set(1);
            scheduler.dispatch();
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::clientName)
                    .containsExactly(AGENT_A.name(), AGENT_B.name());
            freeLeases.set(1);
            scheduler.dispatch();
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::clientName)
                    .containsExactly(AGENT_B.name());
            assertThat(vip.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
            assertThat(agentA.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
        }
    }

    /**
     * A higher client priority evicts the leases that block its request, but only after their requests in flight end.
     * Meanwhile, the profile is reserved for the higher-priority request. The eviction is recorded.
     */
    @Test
    void aHigherPriorityClientEvictsALeaseOnceItsRequestsEnd() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))))
                .thenReturn(ready("lease-9"));
        try (var executor = new InterruptingExecutor()) {
            final var vip = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            assertThat(scheduler.queuedLeaseRequests().getFirst().reservedProfile())
                    .isEqualTo("stub/large");
            verify(decks, never()).evictLease(any(), any());
            scheduler.endRequest(victimRequestPlacement, 10, 0, 5);
            awaitAsserted(() -> verify(decks).evictLease(STUB, new LeaseId("lease-1")));
            assertThat(vip.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
        }
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTED);
        final Eviction eviction = scheduler.evictions().getFirst();
        assertThat(eviction.victimClient()).isEqualTo(AGENT_A.name());
        assertThat(eviction.byClient()).isEqualTo(VIP.name());
        assertThat(eviction.deckServer()).isEqualTo(STUB.name());
        assertThat(eviction.profileId()).isEqualTo(SMALL_A.profile().id());
        assertThat(eviction.reason()).isEqualTo("priority 80 > 50 needs large");
    }

    @Test
    void aLeaseWithNothingInFlightIsEvictedAtOnceAndTheHistoryKeepsTheLatest() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-2"))).thenReturn(ready("lease-2"));
        scheduler.endRequest(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL), 0, 0, 0);
        scheduler.endRequest(placeRequest(AGENT_B, "s-2", new ModelName("small-b")), 0, 0, 0);
        when(decks.acquireLease(SMALL_A, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))))
                .thenReturn(ready("lease-8"));
        when(decks.acquireLease(SMALL_B, ref(VIP, "v-2")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-2"))))
                .thenReturn(ready("lease-9"));
        try (var executor = new InterruptingExecutor()) {
            // the eviction happens at once. The next dispatch places the request; in production, that dispatch is the
            // scheduler's tick
            final var first = executor.submit(() -> placeRequest(VIP, "v-1", SMALL_A_MODEL));
            awaitAsserted(() -> verify(decks).evictLease(STUB, new LeaseId("lease-1")));
            scheduler.dispatch();
            assertThat(first.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-8"));
            final var second = executor.submit(
                    () -> placeRequest(VIP, "v-2", new ModelName("small-b"))
            );
            awaitAsserted(() -> verify(decks).evictLease(STUB, new LeaseId("lease-2")));
            scheduler.dispatch();
            assertThat(second.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
        }
        assertThat(scheduler.evictions())
                .singleElement()
                .satisfies(
                        eviction -> assertThat(eviction.victimClient()).isEqualTo(AGENT_B.name())
                );
    }

    /** Equal priority never evicts. During the victim's minimum lease, a higher priority doesn't evict either. */
    @Test
    void anEqualPriorityOrAFreshLeaseIsNeverEvicted() throws Exception {
        scheduler = scheduler(1, 3600, 10);
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.READY, now()));
        scheduler.endRequest(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL), 0, 0, 0);
        when(decks.acquireLease(eq(SMALL_A), any(SessionRef.class)))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        try (var executor = new InterruptingExecutor()) {
            executor.submit(() -> placeRequest(AGENT_B, "s-2", SMALL_A_MODEL));
            executor.submit(() -> placeRequest(VIP, "v-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            scheduler.dispatch();
            assertThat(scheduler.evictions()).isEmpty();
            assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(READY);
            verify(decks, never()).evictLease(any(), any());
        }
    }

    /**
     * A virtual tier asks for its exact window (32,768 tokens for auto-32k). The fitting profiles come smallest first.
     */
    @Test
    void aTierAsksForItsExactWindowAndTheProfilesComeSmallestFirst() {
        final var almost = new ModelProfileRef(
                STUB,
                new DeckProfile(
                        new ModelProfileId("almost"),
                        new ModelName("stub/almost"),
                        32_000,
                        TokenPrices.NONE,
                        List.of()
                )
        );
        when(decks.profiles()).thenReturn(List.of(LARGE, almost, SMALL_A));
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_B, false, new ModelName("auto-31k")))
                .containsExactly(almost, SMALL_A, LARGE);
    }

    /** Equal client priority never evicts, however long the lease has been held. */
    @Test
    void anEqualPriorityNeverEvictsEvenAfterTheMinimumLease() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        scheduler.endRequest(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL), 0, 0, 0);
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-2")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        try (var executor = new InterruptingExecutor()) {
            executor.submit(() -> placeRequest(AGENT_B, "s-2", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            scheduler.dispatch();
            assertThat(scheduler.evictions()).isEmpty();
            assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(READY);
            assertThat(scheduler.queuedLeaseRequests().getFirst().reservedProfile()).isNull();
            verify(decks, never()).evictLease(any(), any());
        }
    }

    /**
     * A reservation applies only to its profile, and to the profiles that share its capacity on its server. A profile
     * on another server is still placed. In this test, {@code stub}'s reserved {@code large} shares capacity with
     * {@code stub}'s {@code small-b}. {@code stub-2}'s {@code small-b} has the same id, but it's still placed.
     * <p>
     * The queue shows the reservation only on its own request. The reservation is cleared once that request is placed.
     */
    @Test
    void aReservationHoldsBackOnlyItsProfileAndEndsWithItsRequest() throws Exception {
        final var otherStub = new DeckServerRef(
                new DeckServerConfig(
                        new ServerName("stub-2"),
                        "http://stub-2",
                        LOCAL,
                        new ApiKey("deck-key-of-at-least-32-characters"),
                        null
                )
        );
        final var smallBElsewhere = new ModelProfileRef(
                otherStub,
                new DeckProfile(
                        new ModelProfileId("small-b"),
                        new ModelName("stub-2/small-b"),
                        32_768,
                        TokenPrices.NONE,
                        List.of(new ModelProfileId("large"))
                )
        );
        when(decks.profiles()).thenReturn(List.of(SMALL_A, SMALL_B, LARGE, QWEN, smallBElsewhere));
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var victimEnded = new AtomicBoolean();
        when(decks.acquireLease(LARGE, ref(VIP, "v-1"))).thenAnswer(invocation -> {
            if (!victimEnded.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-1")));
            }
            return ready("lease-9");
        });
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-2"))).thenReturn(ready("lease-5"));
        when(decks.acquireLease(QWEN, ref(AGENT_A, "s-3"))).thenReturn(ready("lease-7"));
        when(decks.acquireLease(smallBElsewhere, ref(AGENT_A, "s-4"))).thenReturn(ready("lease-6"));
        try (var executor = new InterruptingExecutor()) {
            final var vip = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var neighbour = executor.submit(
                    () -> placeRequest(AGENT_B, "s-2", new ModelName("small-b"))
            );
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::reservedProfile)
                    .containsExactlyInAnyOrder("stub/large", null));
            assertThat(placeRequest(AGENT_A, "s-3", new ModelName("nebius/Qwen3")).leaseId())
                    .isEqualTo(new LeaseId("lease-7"));
            assertThat(placeRequest(AGENT_A, "s-4", new ModelName("stub-2/small-b")).leaseId())
                    .isEqualTo(new LeaseId("lease-6"));
            victimEnded.set(true);
            scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
            assertThat(vip.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
            assertThat(neighbour.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-5"));
            assertThat(scheduler.queuedLeaseRequests()).isEmpty();
        }
    }

    /**
     * While a profile is reserved for a waiting request, the profiles that share the reserved profile's capacity are
     * left for the request too.
     */
    @Test
    void aReservedProfilesNeighboursAreLeftForTheWaitingRequest() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        try (var executor = new InterruptingExecutor()) {
            executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            executor.submit(() -> placeRequest(AGENT_B, "s-2", new ModelName("small-b")));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            // so the never() below follows a dispatch that saw agent-b's queued request
            scheduler.dispatch();
            verify(decks, never()).acquireLease(eq(SMALL_B), any());
            scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
        }
    }

    /**
     * agent-a's request is in flight on small-a, and agent-b's request is in flight on small-b. VIP's lease requests
     * for these profiles wait for those requests to end, and each profile is reserved for its own lease request.
     * small-b is reserved for v-2, which is queued first. Then small-a is reserved for v-1, which gets its lease once
     * {@code smallAFree} is set.
     */
    private ReservedRequests vipWaitsForBothSmallProfiles(
            final InterruptingExecutor executor,
            final AtomicBoolean smallAFree
    ) throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-2"))).thenReturn(ready("lease-2"));
        final var agentARequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        placeRequest(AGENT_B, "s-2", new ModelName("small-b"));
        when(decks.acquireLease(SMALL_B, ref(VIP, "v-2")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-2"))));
        when(decks.acquireLease(SMALL_A, ref(VIP, "v-1"))).thenAnswer(invocation -> {
            if (!smallAFree.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-1")));
            }
            return ready("lease-8");
        });
        executor.submit(() -> placeRequest(VIP, "v-2", new ModelName("small-b")));
        awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
        final var smallARequest = executor.submit(() -> placeRequest(VIP, "v-1", SMALL_A_MODEL));
        awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests())
                .extracting(LeaseRequestSnapshot::reservedProfile)
                .containsExactly("stub/small-b", "stub/small-a"));
        return new ReservedRequests(agentARequestPlacement, smallARequest);
    }

    /**
     * What {@link #vipWaitsForBothSmallProfiles} sets up: agent-a's placement, and VIP's request for small-a. VIP's
     * request waits for agent-a's placement to end.
     */
    private record ReservedRequests(RequestPlacement agentARequestPlacement, Future<RequestPlacement> smallARequest) {
    }

    /**
     * Placing a request ends its own reservation and leaves the other requests' reservations. v-2 comes first in the
     * queue, so it's still waiting when v-1 is placed. A reservation on small-a doesn't apply to small-b, because the
     * two profiles share no capacity.
     */
    @Test
    void placingAReservedRequestLeavesTheOtherReservationInPlace() throws Exception {
        final var smallAFree = new AtomicBoolean();
        try (var executor = new InterruptingExecutor()) {
            final var reservedRequests = vipWaitsForBothSmallProfiles(executor, smallAFree);
            smallAFree.set(true);
            scheduler.endRequest(reservedRequests.agentARequestPlacement(), 0, 0, 0);
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::reservedProfile)
                    .containsExactly("stub/small-b"));
            assertThat(reservedRequests.smallARequest().get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-8"));
        }
    }

    /**
     * A request that's cancelled (its client has gone) releases its own reservation, and leaves the other requests'
     * reservations.
     */
    @Test
    void aCalledOffRequestGivesUpOnlyItsOwnReservation() throws Exception {
        try (var executor = new InterruptingExecutor()) {
            final var reservedRequests = vipWaitsForBothSmallProfiles(
                    executor,
                    new AtomicBoolean()
            );
            reservedRequests.smallARequest().cancel(true);
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::reservedProfile)
                    .containsExactly("stub/small-b");
        }
    }

    private static LeaseLostException lost(final RequestPlacement lostRequestPlacement) {
        return new LeaseLostException(
                lostRequestPlacement.profileRef().serverRef().name(),
                lostRequestPlacement.leaseId(),
                new IllegalStateException("DECK error 409")
        );
    }

    /**
     * DECK no longer has the session's lease (#118). The request is placed on a new lease without being counted again.
     * The request is in flight on both leases until its caller ends the lost placement. DECK has nothing left to
     * release.
     */
    @Test
    void aLostLeasesRequestIsPlacedOnANewLease() throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenReturn(ready("lease-1"), ready("lease-2"));
        final var lostRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var newRequestPlacement = scheduler.replaceLostLease(
                lostRequestPlacement,
                lost(lostRequestPlacement),
                SMALL_A_MODEL,
                Priority.DEFAULT_REQUEST
        );
        assertThat(newRequestPlacement.leaseId()).isEqualTo(new LeaseId("lease-2"));
        assertThat(session(AGENT_A, "s-1").inFlight()).isEqualTo(2);
        assertThat(session(AGENT_A, "s-1").requests()).isEqualTo(1);
        scheduler.endRequest(lostRequestPlacement, 0, 0, 0);
        final var lostAndReplaced = session(AGENT_A, "s-1");
        assertThat(lostAndReplaced.inFlight()).isEqualTo(1);
        assertThat(lostAndReplaced.leaseId()).isEqualTo(new LeaseId("lease-2"));
        assertThat(lostAndReplaced.leaseState()).isEqualTo(READY);
        verify(decks, never()).releaseLease(any(), any());
    }

    /**
     * Two requests on a lost lease. The first request places the session on a new lease, and the second request uses
     * that lease. So DECK grants one new lease. The loss is logged once, with what DECK said.
     */
    @Test
    void twoRequestsOnALostLeaseShareTheNewOne(
            final CapturedOutput output
    ) throws LeaseBlockedException {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenReturn(ready("lease-1"), ready("lease-2"));
        final var first = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var second = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        assertThat(second.leaseId()).isEqualTo(first.leaseId());
        final var firstPlacedAgain = scheduler.replaceLostLease(
                first,
                lost(first),
                SMALL_A_MODEL,
                Priority.DEFAULT_REQUEST
        );
        final var secondPlacedAgain = scheduler.replaceLostLease(
                second,
                lost(second),
                SMALL_A_MODEL,
                Priority.DEFAULT_REQUEST
        );
        assertThat(firstPlacedAgain.leaseId()).isEqualTo(new LeaseId("lease-2"));
        assertThat(secondPlacedAgain.leaseId()).isEqualTo(new LeaseId("lease-2"));
        verify(decks, times(2)).acquireLease(any(), any());
        final var lossLine = "DECK server stub no longer has lease lease-1 (DECK error 409): placing agent-a/s-1's requests again";
        assertThat(output.getOut().split(Pattern.quote(lossLine), -1)).hasSize(2);
    }

    /**
     * While a lost lease's request waits for a new lease, the session reports its lease as lost, and holds no lease. A
     * lease that DECK reports as ended is logged as ended.
     */
    @Test
    void aSessionWhoseLostLeasesRequestWaitsReportsTheLeaseLost(
            final CapturedOutput output
    ) throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenReturn(ready("lease-1"))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-0"))));
        final var lostRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        try (var executor = new InterruptingExecutor()) {
            executor.submit(
                    () -> scheduler.replaceLostLease(lostRequestPlacement, new LeaseLostException(STUB.name(), lostRequestPlacement.leaseId()), SMALL_A_MODEL, Priority.DEFAULT_REQUEST)
            );
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var waiting = session(AGENT_A, "s-1");
            assertThat(waiting.leaseState()).isEqualTo(LOST);
            assertThat(waiting.leaseId()).isNull();
            assertThat(output.getOut())
                    .contains(
                            "DECK server stub no longer has lease lease-1 (DECK reports it as ended)"
                    );
        }
    }

    /**
     * A request for another model releases the session's lease once its requests end, so the session never holds two
     * leases (#64).
     */
    @Test
    void aModelSwitchReleasesTheOldLeaseFirst() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-2"));
        scheduler.endRequest(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL), 0, 0, 0);
        assertThat(placeRequest(AGENT_A, "s-1", LARGE_MODEL).leaseId())
                .isEqualTo(new LeaseId("lease-2"));
        verify(decks).releaseLease(STUB, new LeaseId("lease-1"));
    }

    /**
     * Suppose DECK reports a lease as ended while the lease's request waits for the lease to be ready. The lease is
     * lost (#118) at once, rather than at the timeout.
     */
    @Test
    void aLeaseThatEndsWhileLoadingIsLost() throws LeaseBlockedException {
        scheduler = scheduler(30, 10, 1);
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        when(decks.lease(STUB, new LeaseId("lease-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.EVICTED, null));
        final var requestPlacement = placeRequest(AGENT_A, "s-1", LARGE_MODEL);
        assertThatThrownBy(() -> scheduler.awaitReady(requestPlacement))
                .isInstanceOf(LeaseLostException.class)
                .hasMessage("DECK server stub no longer has lease lease-1");
        when(decks.lease(STUB, new LeaseId("lease-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), RELEASED, null));
        assertThatThrownBy(() -> scheduler.awaitReady(requestPlacement))
                .isInstanceOf(LeaseLostException.class);
    }

    @Test
    void aRequestWaitsForItsLeaseToBeReadyAskingDeck() throws LeaseBlockedException {
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        when(decks.lease(STUB, new LeaseId("lease-1")))
                .thenReturn(
                        new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null),
                        ready("lease-1")
                );
        final var requestPlacement = placeRequest(AGENT_A, "s-1", LARGE_MODEL);
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(LOADING);
        scheduler.awaitReady(requestPlacement);
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(READY);
        verify(decks, times(2)).lease(STUB, new LeaseId("lease-1"));
        scheduler.awaitReady(requestPlacement);
        verify(decks, times(2)).lease(STUB, new LeaseId("lease-1"));
    }

    /**
     * The wait asks DECK once per poll interval (5 ms here), not in a busy loop. The wait ends at the readiness
     * timeout.
     */
    @Test
    void aLeaseThatNeverBecomesReadyOrAnInterruptedWaitEndsTheWait() throws Exception {
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        when(decks.lease(STUB, new LeaseId("lease-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        final var requestPlacement = placeRequest(AGENT_A, "s-1", LARGE_MODEL);
        assertThatThrownBy(() -> scheduler.awaitReady(requestPlacement))
                .isInstanceOf(LeaseUnavailableException.class)
                .hasMessage("Lease lease-1 never became ready");
        // a one-second timeout at one poll per 5 ms is about 200 polls; without the pause, there would be many
        // thousands of polls
        verify(decks, atMost(MAX_POLLS_IN_A_SECOND)).lease(STUB, new LeaseId("lease-1"));
        currentThread().interrupt();
        try {
            assertThatThrownBy(() -> scheduler.awaitReady(requestPlacement))
                    .isInstanceOf(LeaseUnavailableException.class)
                    .hasMessage("Stopped waiting for lease lease-1: interrupted");
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * A wait can be interrupted while it pauses between polls, when the request's client has gone. Then the wait ends
     * at once, not at the timeout.
     */
    @Test
    void aWaitInterruptedBetweenPollsEndsAtOnce() throws Exception {
        scheduler = scheduler(30, 10, 1);
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        when(decks.lease(STUB, new LeaseId("lease-1")))
                .thenReturn(new DeckLease(new LeaseId("lease-1"), LeaseState.LOADING, null));
        final var requestPlacement = placeRequest(AGENT_A, "s-1", LARGE_MODEL);
        final var outcome = new AtomicReference<Throwable>();
        final var waiting = Thread.ofVirtual().start(() -> {
            try {
                scheduler.awaitReady(requestPlacement);
            } catch (RuntimeException exception) {
                outcome.set(exception);
            }
        });
        awaitAsserted(() -> verify(decks, atLeast(2)).lease(STUB, new LeaseId("lease-1")));
        waiting.interrupt();
        assertThat(waiting.join(WAIT)).isTrue();
        assertThat(outcome.get())
                .isInstanceOf(LeaseUnavailableException.class)
                .hasMessage("Stopped waiting for lease lease-1: interrupted");
    }

    /**
     * A queued request's thread can be interrupted, when the request's client has gone. The request then leaves the
     * queue, and releases the profile reserved for it. Its thread stays interrupted. Its session can queue again.
     */
    @Test
    void anInterruptedQueuedRequestLeavesTheQueueAndGivesUpItsReservation() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var blocked = new AtomicBoolean(true);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1"))).thenAnswer(invocation -> {
            if (blocked.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-1")));
            }
            return ready("lease-9");
        });
        when(decks.acquireLease(SMALL_B, ref(AGENT_B, "s-2"))).thenReturn(ready("lease-5"));
        final var outcome = new AtomicReference<Throwable>();
        final var stillInterrupted = new AtomicBoolean();
        final var queued = Thread.ofVirtual().start(() -> {
            try {
                placeRequest(VIP, "v-1", LARGE_MODEL);
            } catch (RuntimeException exception) {
                outcome.set(exception);
                stillInterrupted.set(currentThread().isInterrupted());
            }
        });
        awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests())
                .extracting(LeaseRequestSnapshot::reservedProfile)
                .containsExactly("stub/large"));
        queued.interrupt();
        assertThat(queued.join(WAIT)).isTrue();
        assertThat(outcome.get())
                .isInstanceOf(LeaseUnavailableException.class)
                .hasMessage("Interrupted while queued")
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(stillInterrupted).isTrue();
        assertThat(scheduler.queuedLeaseRequests()).isEmpty();
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(scheduler.sessions())
                .as("an interrupted placement leaves nothing being placed, so the session can end")
                .extracting(SessionSnapshot::sessionId)
                .doesNotContain(new SessionId("v-1"));
        assertThat(placeRequest(AGENT_B, "s-2", new ModelName("small-b")).leaseId())
                .isEqualTo(new LeaseId("lease-5"));
        blocked.set(false);
        assertThat(placeRequest(VIP, "v-1", LARGE_MODEL).leaseId())
                .isEqualTo(new LeaseId("lease-9"));
    }

    /**
     * A queued request that's cancelled clears the eviction mark that it made (#572). The victim's lease goes back to
     * ready, leaves the history, and isn't evicted when the victim's answer ends. The victim's next request reuses it.
     */
    @Test
    void aCancelledRequestClearsItsEvictionMark() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        try (var executor = new InterruptingExecutor()) {
            final var vipRequest = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            assertThat(scheduler.evictions()).hasSize(1);
            vipRequest.cancel(true);
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).isEmpty());
        }
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(READY);
        assertThat(session(AGENT_A, "s-1").evictPending()).isFalse();
        assertThat(scheduler.evictions()).isEmpty();
        scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
        scheduler.dispatch();
        verify(decks, never()).evictLease(any(), any());
        assertThat(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL).leaseId())
                .isEqualTo(new LeaseId("lease-1"));
    }

    /**
     * When the request that marked a lease is cancelled, another request that outranks the lease's session marks it
     * again. It reserves the profile for itself, and the lease is evicted for it (#572).
     */
    @Test
    void aRequestThatStillOutranksTheVictimMarksItAgain() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var leaseOneEvicted = new AtomicBoolean();
        doAnswer(invocation -> {
            leaseOneEvicted.set(true);
            return null;
        }).when(decks).evictLease(STUB, new LeaseId("lease-1"));
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        when(decks.acquireLease(LARGE, ref(VIP, "v-2"))).thenAnswer(invocation -> {
            if (!leaseOneEvicted.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-1")));
            }
            return ready("lease-9");
        });
        try (var executor = new InterruptingExecutor()) {
            final var firstVipRequest = executor.submit(
                    () -> placeRequest(VIP, "v-1", LARGE_MODEL)
            );
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            final var secondVipRequest = executor.submit(
                    () -> placeRequest(VIP, "v-2", LARGE_MODEL)
            );
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            firstVipRequest.cancel(true);
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests())
                    .singleElement()
                    .satisfies(queued -> {
                        assertThat(queued.sessionId()).isEqualTo(new SessionId("v-2"));
                        assertThat(queued.reservedProfile()).isEqualTo("stub/large");
                    }));
            assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING);
            assertThat(scheduler.evictions()).hasSize(1);
            scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
            assertThat(secondVipRequest.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
        }
        verify(decks).evictLease(STUB, new LeaseId("lease-1"));
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTED);
        // the eviction happened, so its entry stays once its request is placed
        assertThat(scheduler.evictions())
                .singleElement()
                .extracting(Eviction::victimSession)
                .isEqualTo(new SessionId("s-1"));
    }

    /**
     * A request that the victim's session queued while its lease was marked takes the lease once the mark is cleared.
     * Dispatch doesn't release the lease as if the request switched models (#572).
     */
    @Test
    void theVictimsRequestQueuedDuringTheMarkTakesTheLeaseOnceTheMarkIsCleared() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))));
        try (var executor = new InterruptingExecutor()) {
            final var vipRequest = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            final var victimsNextRequest = executor.submit(
                    () -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL)
            );
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            vipRequest.cancel(true);
            assertThat(victimsNextRequest.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
            scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
            scheduler.dispatch();
        }
        verify(decks, never()).releaseLease(any(), any());
        verify(decks, never()).evictLease(any(), any());
        verify(decks, times(1)).acquireLease(SMALL_A, ref(AGENT_A, "s-1"));
        assertThat(session(AGENT_A, "s-1").inFlight()).isEqualTo(1);
    }

    /**
     * A request that is placed before its victim's answer ends clears its mark too. The room came free another way,
     * such as another lease's end, so the victim keeps its lease (#572).
     */
    @Test
    void aRequestPlacedBeforeTheEvictionClearsItsMark() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var blocked = new AtomicBoolean(true);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1"))).thenAnswer(invocation -> {
            if (blocked.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-1")));
            }
            return ready("lease-9");
        });
        try (var executor = new InterruptingExecutor()) {
            final var vipRequest = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            blocked.set(false);
            scheduler.dispatch();
            assertThat(vipRequest.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
        }
        assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(READY);
        assertThat(scheduler.evictions()).isEmpty();
        scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
        scheduler.dispatch();
        verify(decks, never()).evictLease(any(), any());
    }

    /**
     * When a session's queued request is cancelled (its client has gone), the request waiting behind it tries again.
     * The waiting request queues in the cancelled request's place, and gets the lease once a lease is free.
     */
    @Test
    void aRequestWaitingBehindACalledOffOneQueuesInItsPlace() throws Exception {
        final var blocked = new AtomicBoolean(true);
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenAnswer(invocation -> {
            if (blocked.get()) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-0")));
            }
            return ready("lease-1");
        });
        final var firstOutcome = new AtomicReference<Throwable>();
        try (var executor = new InterruptingExecutor()) {
            final var first = Thread.ofVirtual().start(() -> {
                try {
                    placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
                } catch (RuntimeException exception) {
                    firstOutcome.set(exception);
                }
            });
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var behind = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(session(AGENT_A, "s-1").requests()).isEqualTo(2));
            first.interrupt();
            assertThat(first.join(WAIT)).isTrue();
            assertThat(firstOutcome.get())
                    .isInstanceOf(LeaseUnavailableException.class)
                    .hasMessage("Interrupted while queued");
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            blocked.set(false);
            scheduler.dispatch();
            assertThat(behind.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
        }
    }

    /**
     * A request that waited behind its session's cancelled request keeps its arrival when it queues again (#573). So
     * at equal priorities, it's placed before a request of another session that arrived after it.
     */
    @Test
    void aRequestQueuedAgainAfterACancelKeepsItsPlaceInTheQueue() throws Exception {
        final var roomFree = new AtomicBoolean();
        final var testThread = currentThread();
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenAnswer(invocation -> grantIfRoomFree(roomFree, testThread, "lease-1"));
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-2")))
                .thenAnswer(invocation -> grantIfRoomFree(roomFree, testThread, "lease-2"));
        final var firstOutcome = new AtomicReference<Throwable>();
        try (var executor = new InterruptingExecutor()) {
            final var first = Thread.ofVirtual().start(() -> {
                try {
                    placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
                } catch (RuntimeException exception) {
                    firstOutcome.set(exception);
                }
            });
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var behind = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(session(AGENT_A, "s-1").requests()).isEqualTo(2));
            final var later = executor.submit(() -> placeRequest(AGENT_B, "s-2", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            first.interrupt();
            assertThat(first.join(WAIT)).isTrue();
            assertThat(firstOutcome.get()).isInstanceOf(LeaseUnavailableException.class);
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            roomFree.set(true);
            scheduler.dispatch();
            assertThat(behind.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
            assertThat(later.isDone()).isFalse();
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::sessionId)
                    .containsExactly(new SessionId("s-2"));
        }
    }

    /**
     * A request placed again after its lease is lost keeps its arrival (#573). So at equal priorities, it's placed
     * before a request of another session that arrived after it.
     */
    @Test
    void aRequestPlacedAgainAfterALostLeaseKeepsItsPlaceInTheQueue() throws Exception {
        final var roomFree = new AtomicBoolean();
        final var testThread = currentThread();
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenReturn(ready("lease-1"))
                .thenAnswer(invocation -> grantIfRoomFree(roomFree, testThread, "lease-3"));
        when(decks.acquireLease(SMALL_A, ref(AGENT_B, "s-2")))
                .thenAnswer(invocation -> grantIfRoomFree(roomFree, testThread, "lease-2"));
        final var lostRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        try (var executor = new InterruptingExecutor()) {
            final var later = executor.submit(() -> placeRequest(AGENT_B, "s-2", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var placedAgain = executor.submit(() -> scheduler.replaceLostLease(
                    lostRequestPlacement,
                    lost(lostRequestPlacement),
                    SMALL_A_MODEL,
                    Priority.DEFAULT_REQUEST
            ));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            roomFree.set(true);
            scheduler.dispatch();
            final var newRequestPlacement = placedAgain.get(WAIT.toSeconds(), SECONDS);
            assertThat(newRequestPlacement.leaseId()).isEqualTo(new LeaseId("lease-3"));
            assertThat(newRequestPlacement.arrival()).isEqualTo(lostRequestPlacement.arrival());
            assertThat(later.isDone()).isFalse();
        }
    }

    /**
     * Grants {@code leaseId} and takes the room, if the room is free and the test's own thread asks. Otherwise the
     * lease is blocked by a lease that no session holds, so nothing is evicted. A dispatch that a request's wake starts
     * on the dispatcher thread can then never give the room to the wrong request. Mockito answers on the thread that
     * calls the mock.
     */
    private static DeckLease grantIfRoomFree(
            final AtomicBoolean roomFree,
            final Thread testThread,
            final String leaseId
    ) throws LeaseBlockedException {
        if (currentThread() == testThread && roomFree.getAndSet(false)) {
            return ready(leaseId);
        }
        throw new LeaseBlockedException(List.of(new LeaseId("lease-0")));
    }

    /**
     * A request can wait behind its session's queued request. When the waiting request is interrupted, it stops and
     * keeps its interrupt. The queued request stays. Once both are interrupted, nothing of the session is being placed,
     * so the tick can end it (#612's review).
     */
    @Test
    void aRequestWaitingBehindItsSessionsQueuedOneStopsWhenInterrupted() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-0"))));
        try (var executor = new InterruptingExecutor()) {
            executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var outcome = new AtomicReference<Throwable>();
            final var stillInterrupted = new AtomicBoolean();
            final var behind = Thread.ofVirtual().start(() -> {
                try {
                    placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
                } catch (RuntimeException exception) {
                    outcome.set(exception);
                    stillInterrupted.set(currentThread().isInterrupted());
                }
            });
            awaitAsserted(() -> assertThat(session(AGENT_A, "s-1").requests()).isEqualTo(2));
            behind.interrupt();
            assertThat(behind.join(WAIT)).isTrue();
            assertThat(outcome.get())
                    .isInstanceOf(LeaseUnavailableException.class)
                    .hasMessage("Interrupted while queued")
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(stillInterrupted).isTrue();
            assertThat(scheduler.queuedLeaseRequests()).hasSize(1);
        }
        scheduler.tick(now().plus(SESSION_IDLE).plusSeconds(1));
        assertThat(scheduler.sessions())
                .as("both interrupted placements leave nothing being placed, so the session ends")
                .isEmpty();
    }

    /**
     * #64: a request can arrive while its session's lease request is queued. The new request waits for the queued lease
     * request, then shares the lease that the queued request gets. The new request doesn't queue for a second lease,
     * which nothing would ever release.
     */
    @Test
    void aRequestThatArrivesWhileItsSessionIsQueuedSharesTheLeaseItGets() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-0"))))
                .thenReturn(ready("lease-1"));
        try (var executor = new InterruptingExecutor()) {
            final var first = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(1));
            final var second = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(session(AGENT_A, "s-1").requests()).isEqualTo(2));
            assertThat(scheduler.queuedLeaseRequests()).hasSize(1);
            scheduler.dispatch();
            assertThat(first.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
            assertThat(second.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
        }
        verify(decks, times(2)).acquireLease(any(), any());
        assertThat(session(AGENT_A, "s-1").inFlight()).isEqualTo(2);
    }

    @Test
    void aTickReleasesIdleLeasesAndAnEndedRequestCountsItsUsage() throws LeaseBlockedException {
        final var idleScheduler = new Scheduler(
                decks,
                new DealerProperties(
                        new ApiKey("metrics-key-of-at-least-32-characters"),
                        new Timers(10, 0, 1, 5, 500, 1000, 5, 1000, 30000, 86400),
                        new Timeouts(5, 10, 5, 300, 5),
                        10,
                        List.of(AGENT_A),
                        List.of()
                )
        );
        when(decks.acquireLease(QWEN, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var requestPlacement = idleScheduler.placeRequest(
                AGENT_A,
                new SessionId("s-1"),
                new ModelName("nebius/Qwen3"),
                Priority.DEFAULT_REQUEST
        );
        idleScheduler.tick();
        verify(decks, never()).releaseLease(any(), any());
        idleScheduler.endRequest(requestPlacement, 1000, 200, 500);
        final var snapshot = idleScheduler.sessions().getFirst();
        assertThat(snapshot.promptTokens()).isEqualTo(1000);
        assertThat(snapshot.costUsd()).isEqualTo(PRICES.costUsd(1000, 200, 500));
        awaitAsserted(() -> {
            idleScheduler.tick();
            verify(decks).releaseLease(QWEN.serverRef(), new LeaseId("lease-1"));
        });
        assertThat(idleScheduler.sessions().getFirst().leaseState()).isEqualTo(RELEASED_IDLE);
        idleScheduler.close();
    }

    /**
     * A request's stream can end on a thread that its client interrupted. Ending the request there makes no DECK call,
     * so the dispatcher thread places another client's queued request (#571).
     */
    @Test
    void endingARequestOnAnInterruptedThreadLeavesOtherClientsLeaseCallsAlone() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var agentARequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        final var agentBTries = stubLeaseCallFailingWhenInterrupted(
                SMALL_B,
                ref(AGENT_B, "s-2"),
                "lease-2"
        );
        try (var executor = new InterruptingExecutor()) {
            final var agentBRequest = executor.submit(
                    () -> placeRequest(AGENT_B, "s-2", new ModelName("small-b"))
            );
            awaitAsserted(() -> assertThat(agentBTries.get()).isEqualTo(1));
            currentThread().interrupt();
            try {
                scheduler.endRequest(agentARequestPlacement, 0, 0, 0);
            } finally {
                Thread.interrupted();
            }
            assertThat(agentBRequest.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-2"));
        }
    }

    /**
     * A request whose client has already gone queues, and its own thread cancels it at once. The dispatch that its
     * queueing wakes still places another client's queued request, from a thread that no client interrupts (#571).
     */
    @Test
    void aRequestQueuedOnAnInterruptedThreadLeavesOtherClientsLeaseCallsAlone() throws Exception {
        final var agentBTries = stubLeaseCallFailingWhenInterrupted(
                SMALL_B,
                ref(AGENT_B, "s-2"),
                "lease-2"
        );
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-other"))));
        try (var executor = new InterruptingExecutor()) {
            final var agentBRequest = executor.submit(
                    () -> placeRequest(AGENT_B, "s-2", new ModelName("small-b"))
            );
            awaitAsserted(() -> assertThat(agentBTries.get()).isEqualTo(1));
            currentThread().interrupt();
            try {
                assertThatThrownBy(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL))
                        .isInstanceOf(LeaseUnavailableException.class);
            } finally {
                Thread.interrupted();
            }
            assertThat(agentBRequest.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-2"));
        }
    }

    /** A dispatch that fails is logged, and the dispatcher places the request at its next wake. */
    @Test
    void aFailedDispatchIsLoggedAndTheNextWakeDispatchesAgain(
            final CapturedOutput output
    ) throws Exception {
        when(decks.profiles())
                .thenThrow(new IllegalStateException("profiles unreadable"))
                .thenReturn(List.of(SMALL_A, SMALL_B, LARGE, QWEN));
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        try (var executor = new InterruptingExecutor()) {
            final var queued = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            awaitAsserted(() -> assertThat(output.getOut()).contains(
                    "Dispatch failed; the next wake dispatches again",
                    "profiles unreadable"
            ));
            scheduler.tick();
            assertThat(queued.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
        }
    }

    /** A request that ends after the scheduler closes still counts out: its wake finds the dispatcher stopped. */
    @Test
    void aRequestThatEndsAfterTheSchedulerClosesStillEnds() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var requestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        scheduler.close();
        scheduler.endRequest(requestPlacement, 0, 0, 0);
        assertThat(session(AGENT_A, "s-1").inFlight()).isZero();
    }

    /**
     * A dispatch asked for while another runs, and not started when the scheduler closes, asks DECK for no lease.
     */
    @Test
    void aDispatchNotStartedWhenTheSchedulerClosesTakesNoLease() throws Exception {
        final var firstLeaseCallStarted = new CountDownLatch(1);
        final var firstLeaseCallMayEnd = new CountDownLatch(1);
        final var leaseCalls = new AtomicInteger();
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenAnswer(invocation -> {
            if (leaseCalls.incrementAndGet() > 1) {
                return ready("lease-1");
            }
            // asks for one more dispatch, which can't start while this one runs
            scheduler.tick();
            firstLeaseCallStarted.countDown();
            firstLeaseCallMayEnd.await(WAIT.toSeconds(), SECONDS);
            throw new LeaseBlockedException(List.of(new LeaseId("lease-other")));
        });
        try (var executor = new InterruptingExecutor()) {
            executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            assertThat(firstLeaseCallStarted.await(WAIT.toSeconds(), SECONDS)).isTrue();
            final var closingThread = Thread.ofPlatform().start(scheduler::close);
            // JDK 21's ExecutorService.close() calls shutdown(), then waits in awaitTermination(1 day): the closing
            // thread's only timed wait. So TIMED_WAITING means the executor is shut down
            awaitAsserted(() -> assertThat(closingThread.getState()).isEqualTo(TIMED_WAITING));
            firstLeaseCallMayEnd.countDown();
            assertThat(closingThread.join(WAIT)).isTrue();
        }
        assertThat(leaseCalls.get()).isEqualTo(1);
    }

    /**
     * Wakes that come while a dispatch runs make one more dispatch (D434). The stand-in for DECK wakes the scheduler
     * three times from inside the first lease call, on the dispatcher thread, and refuses the first two calls. The
     * dispatcher thread then waits with nothing to run after two calls. A third wake places the request.
     */
    @Test
    void wakesDuringADispatchMakeOneMoreDispatch() throws Exception {
        final var leaseCalls = new AtomicInteger();
        final var dispatcherThread = new AtomicReference<Thread>();
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenAnswer(invocation -> {
            final var leaseCall = leaseCalls.incrementAndGet();
            if (leaseCall == 1) {
                dispatcherThread.set(currentThread());
                scheduler.tick();
                scheduler.tick();
                scheduler.tick();
            }
            if (leaseCall < 3) {
                throw new LeaseBlockedException(List.of(new LeaseId("lease-other")));
            }
            return ready("lease-1");
        });
        try (var executor = new InterruptingExecutor()) {
            final var queued = executor.submit(() -> placeRequest(AGENT_A, "s-1", SMALL_A_MODEL));
            // an idle executor's thread waits for its next task; with a dispatch still queued, it never does
            awaitAsserted(() -> {
                assertThat(dispatcherThread.get()).isNotNull();
                assertThat(dispatcherThread.get().getState()).isEqualTo(WAITING);
                assertThat(leaseCalls.get()).isEqualTo(2);
            });
            scheduler.tick();
            assertThat(queued.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-1"));
        }
        assertThat(leaseCalls.get()).isEqualTo(3);
    }

    /**
     * A victim's request can end on a thread that its client interrupted. The eviction that its end allows is made
     * from a thread that no client interrupts, and the higher-priority request is placed (#571).
     */
    @Test
    void theEvictionThatAnInterruptedRequestAllowsRunsOnTheDispatcherThread() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        final var victimRequestPlacement = placeRequest(AGENT_A, "s-1", SMALL_A_MODEL);
        when(decks.acquireLease(LARGE, ref(VIP, "v-1")))
                .thenThrow(new LeaseBlockedException(List.of(new LeaseId("lease-1"))))
                .thenReturn(ready("lease-9"));
        final var evictionsFromInterruptedThreads = new AtomicInteger();
        doAnswer(invocation -> {
            if (currentThread().isInterrupted()) {
                evictionsFromInterruptedThreads.incrementAndGet();
            }
            return null;
        }).when(decks).evictLease(STUB, new LeaseId("lease-1"));
        try (var executor = new InterruptingExecutor()) {
            final var vip = executor.submit(() -> placeRequest(VIP, "v-1", LARGE_MODEL));
            awaitAsserted(
                    () -> assertThat(session(AGENT_A, "s-1").leaseState()).isEqualTo(EVICTING)
            );
            currentThread().interrupt();
            try {
                scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
            } finally {
                Thread.interrupted();
            }
            assertThat(vip.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-9"));
        }
        verify(decks).evictLease(STUB, new LeaseId("lease-1"));
        assertThat(evictionsFromInterruptedThreads.get()).isZero();
    }

    /**
     * Runs a test's concurrent requests. When the test ends, the executor interrupts any requests still waiting,
     * whereas an {@link ExecutorService}'s {@code close()} would wait for them. So a request can't block the test when
     * the test leaves it queued, or when a broken placement leaves it waiting forever. An interrupted request leaves
     * the queue (#66).
     */
    private static final class InterruptingExecutor implements AutoCloseable {
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        <T> Future<T> submit(final Callable<T> request) {
            return executor.submit(request);
        }

        @Override
        public void close() throws InterruptedException {
            executor.shutdownNow();
            if (!executor.awaitTermination(WAIT.toSeconds(), SECONDS)) {
                throw new AssertionError(
                        "A request was still waiting " + WAIT + " after its interrupt"
                );
            }
        }
    }

}
