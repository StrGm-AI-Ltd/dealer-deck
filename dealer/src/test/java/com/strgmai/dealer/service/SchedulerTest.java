package com.strgmai.dealer.service;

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
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atMost;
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
import com.strgmai.dealer.exception.LeaseBlockedException;
import com.strgmai.dealer.exception.LeaseLostException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.model.DeckServerRef;
import com.strgmai.dealer.model.Eviction;
import com.strgmai.dealer.model.LeaseRequestSnapshot;
import com.strgmai.dealer.model.ModelProfileRef;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.SessionSnapshot;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.deck.client.model.DeckProfile;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The scheduler, with DECK stood in for: which profiles a request may use, how it's placed on a lease or queued, how a
 * higher-priority client evicts, how leases idle out, and what it reports. Its tests use no real time but short timers.
 */
// 3 s: three times the slowest test (a one-second readiness timeout), and under PIT's own timeout for a test (1.25
// times its normal time plus 4 s). A request a mutant leaves waiting forever, a broken dispatch or eviction, then fails
// its test here, its thread interrupted, instead of PIT timing the mutant out and starting a new JVM for the next one
@Timeout(3)
@ExtendWith(OutputCaptureExtension.class)
class SchedulerTest {
    private static final ModelName SMALL_A_MODEL = new ModelName("small-a");
    private static final ModelName LARGE_MODEL = new ModelName("large");
    private static final Instant LONG_AGO = now().minusSeconds(3600);
    /**
     * How long a test waits for what normally takes milliseconds. Under the class's timeout, so a wait that fails ends
     * the test itself, before the timeout's interrupt can arrive in the middle of it.
     */
    private static final Duration WAIT = Duration.ofSeconds(2);
    /**
     * How often a wait checks its condition. At Awaitility's default, 100 ms, each wait lasted a tenth of a second at
     * least, and PIT pays for it again for every mutant it runs the test against.
     */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(5);
    /** Twice the polls a one-second readiness timeout allows at the test's 5 ms interval. */
    private static final int MAX_POLLS_IN_A_SECOND = 400;

    private final DeckRegistry decks = mock(DeckRegistry.class);
    private Scheduler scheduler = scheduler(1, 10, 1);

    SchedulerTest() {
        when(decks.profiles()).thenReturn(List.of(SMALL_A, SMALL_B, LARGE, QWEN));
    }

    private Scheduler scheduler(
            final int readinessTimeoutSeconds,
            final int minLeaseSeconds,
            final int evictionHistory
    ) {
        return new Scheduler(
                decks,
                new DealerProperties(
                        "metrics-key",
                        new Timers(minLeaseSeconds, 10, readinessTimeoutSeconds, 5, 500, 1000, 5),
                        new Timeouts(5, 10, 5, 300, 5),
                        evictionHistory,
                        List.of(AGENT_A, AGENT_B, VIP),
                        List.of()
                )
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

    /** Waits up to {@link #WAIT} for the assertion to hold, checking it every {@link #POLL_INTERVAL}. */
    private static void awaitAsserted(final ThrowingRunnable assertion) {
        await().atMost(WAIT).pollInterval(POLL_INTERVAL).untilAsserted(assertion);
    }

    @Test
    void aClientNamesAProfileByItsIdOrItsModelAndOnlyReachesExternalOnesWhenAllowed() {
        assertThat(scheduler.candidateProfiles(AGENT_A, SMALL_A_MODEL)).containsExactly(SMALL_A);
        assertThat(scheduler.candidateProfiles(AGENT_A, new ModelName("stub/small-a")))
                .containsExactly(SMALL_A);
        assertThat(scheduler.candidateProfiles(AGENT_A, new ModelName("nebius/Qwen3")))
                .containsExactly(QWEN);
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("nebius/Qwen3"))).isEmpty();
        assertThat(scheduler.candidateProfiles(AGENT_A, new ModelName("none"))).isEmpty();
    }

    /** A virtual model asks for a context window: local profiles that fit, smallest first, then external ones if allowed. */
    @Test
    void aVirtualModelIsEveryProfileWithAContextWindowLargeEnough() {
        assertThat(scheduler.candidateProfiles(AGENT_A, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, SMALL_B, LARGE, QWEN);
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, SMALL_B, LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("auto-128k")))
                .containsExactly(LARGE);
        // not a tier: N thousand tokens
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("auto-100k")))
                .containsExactly(LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_A, new ModelName("auto-200k")))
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

    /** A blocked or failing profile gives way to the next candidate. */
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
     * Nothing placeable, and no client to outrank: the request waits in the queue until a dispatch can place it. The
     * scheduler's tick dispatches, so the request is placed without another one arriving or ending.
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
            scheduler.tick();
            assertThat(scheduler.queuedLeaseRequests()).isEmpty();
            assertThat(queued.get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-3"));
        }
        assertThat(scheduler.evictions()).isEmpty();
    }

    /**
     * Dispatch places the queue by client priority, then in the order the requests arrived: a higher priority that
     * arrives later goes first, and of two equal ones, the one that arrived first.
     */
    @Test
    void theQueueIsPlacedByClientPriorityThenByArrival() throws Exception {
        final var freeLeases = new AtomicInteger();
        when(decks.acquireLease(eq(SMALL_A), any(SessionRef.class))).thenAnswer(invocation -> {
            if (freeLeases.getAndDecrement() <= 0) {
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
     * A higher client priority evicts the leases in its way, but only once their requests in flight end; the profile is
     * reserved for it meanwhile, and the eviction is recorded.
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
            verify(decks).evictLease(STUB, new LeaseId("lease-1"));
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
            // the eviction happens at once; the next dispatch, the scheduler's tick in production, places the request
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

    /** Equal priority never evicts, and nor does a higher one within the victim's minimum lease. */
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

    /** A virtual tier asks for its exact window (32,768 tokens for auto-32k), and the fitting profiles come smallest first. */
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
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("auto-32k")))
                .containsExactly(SMALL_A, LARGE);
        assertThat(scheduler.candidateProfiles(AGENT_B, new ModelName("auto-31k")))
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
     * A reservation holds back only its profile and those sharing its capacity on its server: a profile elsewhere is
     * still placed, even one whose id it shares capacity with on its own server. The queue shows the reservation on its
     * own request only, and it's cleared once that request is placed.
     */
    @Test
    void aReservationHoldsBackOnlyItsProfileAndEndsWithItsRequest() throws Exception {
        final var otherStub = new DeckServerRef(
                new DeckServerConfig(
                        new ServerName("stub-2"),
                        "http://stub-2",
                        LOCAL,
                        "deck-key",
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
            awaitAsserted(() -> assertThat(scheduler.queuedLeaseRequests()).hasSize(2));
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::reservedProfile)
                    .containsExactlyInAnyOrder("stub/large", null);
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

    /** While a profile is reserved for a waiting request, the profiles that share its capacity are left for it too. */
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
            verify(decks, never()).acquireLease(eq(SMALL_B), any());
            scheduler.endRequest(victimRequestPlacement, 0, 0, 0);
        }
    }

    /**
     * agent-a's request is in flight on small-a and agent-b's on small-b, and VIP's lease requests for them wait for
     * those requests to end, each profile reserved for its own: v-2's for small-b, queued first, then v-1's for small-a,
     * which gets its lease once {@code smallAFree} is set.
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

    /** What {@link #vipWaitsForBothSmallProfiles} sets up: agent-a's placement, and VIP's request for small-a, waiting for it to end. */
    private record ReservedRequests(RequestPlacement agentARequestPlacement, Future<RequestPlacement> smallARequest) {
    }

    /**
     * Placing a request ends its own reservation and leaves the others'. v-2 comes first in the queue, so it's still
     * waiting when v-1 is placed. A reservation on small-a doesn't hold back small-b: the two share no capacity.
     */
    @Test
    void placingAReservedRequestLeavesTheOtherReservationInPlace() throws Exception {
        final var smallAFree = new AtomicBoolean();
        try (var executor = new InterruptingExecutor()) {
            final var reservedRequests = vipWaitsForBothSmallProfiles(executor, smallAFree);
            smallAFree.set(true);
            scheduler.endRequest(reservedRequests.agentARequestPlacement(), 0, 0, 0);
            assertThat(scheduler.queuedLeaseRequests())
                    .extracting(LeaseRequestSnapshot::reservedProfile)
                    .containsExactly("stub/small-b");
            assertThat(reservedRequests.smallARequest().get(WAIT.toSeconds(), SECONDS).leaseId())
                    .isEqualTo(new LeaseId("lease-8"));
        }
    }

    /** A request that's called off (its client has gone) gives up its own reservation, and leaves the others'. */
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
     * DECK no longer has the session's lease (#118): the request is placed on a new lease without being counted again,
     * and in flight on both until its caller ends the lost placement. DECK has nothing left to release.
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
     * Two requests on a lost lease: the first places the session on a new lease, and the second uses it, so DECK grants
     * one. The loss is logged once, with what DECK said.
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
     * While a lost lease's request waits for a new lease, the session reports its lease as lost, and holds none. A lease
     * DECK reports as ended is logged as such.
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

    /** A request for another model releases the session's lease once its requests end, so it never holds two (#64). */
    @Test
    void aModelSwitchReleasesTheOldLeaseFirst() throws Exception {
        when(decks.acquireLease(SMALL_A, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-1"));
        when(decks.acquireLease(LARGE, ref(AGENT_A, "s-1"))).thenReturn(ready("lease-2"));
        scheduler.endRequest(placeRequest(AGENT_A, "s-1", SMALL_A_MODEL), 0, 0, 0);
        assertThat(placeRequest(AGENT_A, "s-1", LARGE_MODEL).leaseId())
                .isEqualTo(new LeaseId("lease-2"));
        verify(decks).releaseLease(STUB, new LeaseId("lease-1"));
    }

    /** A lease DECK reports as ended while its request waits for it to be ready is lost (#118), at once rather than at the timeout. */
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

    /** The wait asks DECK once per poll interval (5 ms here), not in a busy loop, and gives up at the readiness timeout. */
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
        // a one-second timeout at one poll per 5 ms is about 200 polls; without the pause, it would be many thousands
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

    /** A wait interrupted while it pauses between polls (the request's client has gone) ends at once, not at the timeout. */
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
     * A queued request whose thread is interrupted (its client has gone) leaves the queue, gives up the profile reserved
     * for it, and keeps its interrupt; its session can queue again.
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
        assertThat(placeRequest(AGENT_B, "s-2", new ModelName("small-b")).leaseId())
                .isEqualTo(new LeaseId("lease-5"));
        blocked.set(false);
        assertThat(placeRequest(VIP, "v-1", LARGE_MODEL).leaseId())
                .isEqualTo(new LeaseId("lease-9"));
    }

    /**
     * When a session's queued request is called off (its client has gone), the request waiting behind it tries again:
     * it queues in its place, and gets the lease once one is free.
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

    /** A request waiting behind its session's queued one stops when interrupted, and keeps its interrupt; the queued one stays. */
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
    }

    /**
     * #64: a request that arrives while its session's lease request is queued waits for it, then shares the lease it
     * gets, instead of queuing a second one that nothing would ever release.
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
                        "metrics-key",
                        new Timers(10, 0, 1, 5, 500, 1000, 5),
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
    }

    /**
     * Runs a test's concurrent requests, and interrupts any still waiting when the test ends, where an
     * {@link ExecutorService}'s {@code close()} would wait for them: a request the test leaves queued, or that a broken
     * placement leaves waiting forever, can't hold the test up. An interrupted request leaves the queue (#66).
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
