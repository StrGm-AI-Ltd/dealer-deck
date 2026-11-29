package ai.strgm.deck.stub.service;

import static java.lang.Math.round;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import ai.strgm.deck.api.model.Implementation;
import ai.strgm.deck.api.model.LeaseState;
import ai.strgm.deck.api.model.Readiness;
import ai.strgm.deck.api.model.WorkerState;
import ai.strgm.deck.config.DeckProperties;
import ai.strgm.deck.exception.LeaseConflictException;
import ai.strgm.deck.exception.UnknownProfileException;
import ai.strgm.deck.model.LeaseSnapshot.TokenUsage;
import ai.strgm.deck.model.OfferedProfile;
import ai.strgm.deck.model.OfferedProfile.LeaseReduction;
import ai.strgm.deck.model.OfferedProfile.Quantization;
import ai.strgm.deck.model.OfferedProfile.SpeedPoint;
import ai.strgm.deck.model.ServerState.Worker;
import ai.strgm.deck.stub.config.StubProperties;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ProfileId;
import ai.strgm.types.ServerName;
import ai.strgm.types.SessionRef;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The simulated local DECK server: its workers and profiles, how a lease loads a profile onto its workers, and how a
 * completion is paced. Its pauses are recorded instead of slept, so every simulated duration is checked exactly.
 */
class StubServerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ProfileId SMALL_A = new ProfileId("small-a");
    private static final ProfileId SMALL_B = new ProfileId("small-b");
    private static final ProfileId LARGE = new ProfileId("large");
    private static final int POLL_MILLIS = 7;
    /** The large profile's load at time factor 1, which no other pause lasts. */
    private static final long LARGE_LOAD_MILLIS = 6000;

    private final List<Long> pauses = new CopyOnWriteArrayList<>();
    private final StubServer server = stub(1.0, 60);

    private StubServer stub(final double timeFactor, final int loadingWaitSeconds) {
        return new StubServer(new DeckProperties(new ServerName("stub"), "deck-key", 30), new StubProperties(timeFactor, loadingWaitSeconds, POLL_MILLIS),
                JSON, pauses::add);
    }

    private static ChatRequest chatRequest(
            final int promptChars,
            final int maxTokens,
            final boolean includeUsage
    ) {
        return ChatRequest.parse("{\"stream\": true, \"max_tokens\": " + maxTokens + ", \"stream_options\": {\"include_usage\": " + includeUsage
                + "}, \"messages\": [{\"role\": \"user\", \"content\": \"" + "x".repeat(promptChars) + "\"}]}", JSON);
    }

    private String complete(
            final StubServer stub,
            final LeaseId leaseId,
            final ChatRequest chatRequest
    ) throws IOException {
        final var out = new ByteArrayOutputStream();
        stub.openChatStream(leaseId, null, chatRequest).writeTo(out);
        return out.toString(UTF_8);
    }

    private LeaseId lease(final ProfileId profileId, final String session) {
        return server.acquireLease(profileId, new SessionRef(session)).lease().id();
    }

    private static long contentChunks(final String completion) {
        return completion.lines()
                .filter(line -> line.contains("\"content\""))
                .count();
    }

    @Test
    void theProfilesShareWorkersSoALeaseOnOneReducesTheOthers() {
        final var profiles = server.modelProfiles();
        assertThat(profiles.serverName()).isEqualTo(new ServerName("stub"));
        assertThat(profiles.implementation()).isEqualTo(Implementation.STUB);
        assertThat(profiles.profiles()).extracting(OfferedProfile::id).containsExactly(SMALL_A, SMALL_B, LARGE);
        final var smallA = profiles.profiles().getFirst();
        assertThat(smallA.leaseReductions()).containsExactly(new LeaseReduction(LARGE, 1));
        assertThat(smallA.readiness()).isEqualTo(Readiness.LOADED);
        assertThat(smallA.quantization()).isEqualTo(new Quantization("q4_k_m", 4.0));
        assertThat(smallA.prices().inputPerMTok()).isZero();
        assertThat(smallA.maxLeases()).isEqualTo(1);
        assertThat(smallA.loadingTimeMs()).isEqualTo(3000);
        final var large = profiles.profiles().get(2);
        assertThat(large.leaseReductions()).containsExactly(new LeaseReduction(SMALL_A, 1), new LeaseReduction(SMALL_B, 1));
        assertThat(large.readiness()).isEqualTo(Readiness.UNLOADED);
        assertThat(large.contextWindow()).isEqualTo(131072);
    }

    /** A faster stub advertises faster speeds and shorter loads, so DEALER plans with the times it will see. */
    @Test
    void theTimeFactorScalesTheAdvertisedSpeedsAndLoads() {
        final var smallA = stub(0.5, 60).modelProfiles().profiles().getFirst();
        assertThat(smallA.loadingTimeMs()).isEqualTo(1500);
        assertThat(smallA.speeds().getFirst()).isEqualTo(new SpeedPoint(4096, 1600, 80));
    }

    @Test
    void aLeaseOnALoadedProfileIsReadyAndTakesItsWorker() {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        assertThat(server.lease(leaseId).state()).isEqualTo(LeaseState.READY);
        assertThat(server.modelProfiles().profiles().getFirst().activeLeases()).isEqualTo(1);
        assertThat(server.state().workers()).containsExactly(new Worker("w1", "small-a", WorkerState.LEASED), new Worker("w2", "small-b", WorkerState.IDLE));
        assertThat(server.state().spendUsd()).isZero();
    }

    @Test
    void aLeaseOnAProfileThatSharesALeasedWorkerIsBlocked() {
        final var smallA = lease(SMALL_A, "agent-a/s-1");
        assertThatThrownBy(() -> lease(LARGE, "agent-b/s-1"))
                .isInstanceOfSatisfying(LeaseConflictException.class, conflict -> assertThat(conflict.blockers()).containsExactly(smallA))
                .hasMessage("Profile large is blocked by active leases");
        assertThat(server.acquireLease(SMALL_B, new SessionRef("agent-b/s-1")).created()).isTrue();
    }

    @Test
    void anUnknownProfileIsRefused() {
        assertThatThrownBy(() -> lease(new ProfileId("none"), "agent-a/s-1")).isInstanceOf(UnknownProfileException.class);
    }

    /** A lease on an unloaded profile loads it onto its workers, then becomes ready; the profiles they held are unloaded. */
    @Test
    void aLeaseOnAnUnloadedProfileLoadsItFirst() {
        final var loadGate = new CountDownLatch(1);
        final var gatedStub = new StubServer(new DeckProperties(new ServerName("stub"), "deck-key", 30), new StubProperties(1.0, 60, POLL_MILLIS), JSON,
                millis -> {
                    pauses.add(millis);
                    if (millis == LARGE_LOAD_MILLIS) {
                        awaitQuietly(loadGate);
                    }
                });
        final var leaseId = gatedStub.acquireLease(LARGE, new SessionRef("vip/v-1")).lease().id();
        assertThat(gatedStub.lease(leaseId).state()).isEqualTo(LeaseState.LOADING);
        assertThat(gatedStub.state().workers()).extracting(Worker::state).containsOnly(WorkerState.LOADING);
        assertThat(gatedStub.state().workers()).extracting(Worker::loadedProfile).containsOnly("loading large");
        loadGate.countDown();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(gatedStub.lease(leaseId).state()).isEqualTo(LeaseState.READY));
        assertThat(gatedStub.state().workers()).containsExactly(new Worker("w1", "large", WorkerState.LEASED), new Worker("w2", "large", WorkerState.LEASED));
        assertThat(gatedStub.modelProfiles().profiles()).extracting(OfferedProfile::readiness)
                .containsExactly(Readiness.UNLOADED, Readiness.UNLOADED, Readiness.LOADED);
        assertThat(pauses).contains(LARGE_LOAD_MILLIS);
    }

    /** A completion's first token waits for the lease to load, polling, then for the time to the first token. */
    @Test
    void aCompletionOnALoadingLeaseWaitsForTheLoad() throws Exception {
        final var loadGate = new CountDownLatch(1);
        final var gatedStub = new StubServer(new DeckProperties(new ServerName("stub"), "deck-key", 30), new StubProperties(1.0, 60, POLL_MILLIS), JSON,
                millis -> {
                    pauses.add(millis);
                    if (millis == LARGE_LOAD_MILLIS) {
                        awaitQuietly(loadGate);
                    } else if (millis == POLL_MILLIS) {
                        sleepQuietly(1);
                    }
                });
        final var leaseId = gatedStub.acquireLease(LARGE, new SessionRef("vip/v-1")).lease().id();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var completion = executor.submit(() -> complete(gatedStub, leaseId, chatRequest(40, 3, false)));
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(pauses).contains((long) POLL_MILLIS));
            assertThat(completion.isDone()).isFalse();
            loadGate.countDown();
            assertThat(contentChunks(completion.get())).isEqualTo(3);
        }
    }

    /** A lease that's still loading when the wait runs out streams anyway: the stub doesn't hold a request forever. */
    @Test
    void aCompletionStopsWaitingForALoadAfterTheLoadingWait() throws IOException {
        final var loadGate = new CountDownLatch(1);
        final var impatientStub = new StubServer(new DeckProperties(new ServerName("stub"), "deck-key", 30), new StubProperties(1.0, 0, POLL_MILLIS), JSON,
                millis -> {
                    pauses.add(millis);
                    if (millis == LARGE_LOAD_MILLIS) {
                        awaitQuietly(loadGate);
                    }
                });
        final var leaseId = impatientStub.acquireLease(LARGE, new SessionRef("vip/v-1")).lease().id();
        assertThat(contentChunks(complete(impatientStub, leaseId, chatRequest(40, 2, false)))).isEqualTo(2);
        assertThat(pauses).doesNotContain((long) POLL_MILLIS);
        loadGate.countDown();
    }

    @Test
    void aCompletionIsItsTokensThenItsFinishItsUsageAndDone() throws IOException {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        final var completion = complete(server, leaseId, chatRequest(400, 5, true));
        assertThat(contentChunks(completion)).isEqualTo(5);
        assertThat(completion).contains("\"role\":\"assistant\",\"content\":\"Here \"").contains("\"finish_reason\":\"stop\"")
                .contains("\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5").endsWith("data: [DONE]\n\n");
        assertThat(server.lease(leaseId).usage()).isEqualTo(new TokenUsage(100, 0, 5, false));
    }

    @Test
    void aCompletionWithoutAMaximumHasTheDefaultLengthAndOneWithAHugeOneAsManyWordsAsTheStubHas() throws IOException {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        final var byDefault = complete(server, leaseId, chatRequest(40, 0, false));
        assertThat(contentChunks(byDefault)).isEqualTo(40);
        assertThat(byDefault).doesNotContain("\"usage\"");
        final var clamped = complete(server, leaseId, chatRequest(40, 1000, false));
        assertThat(contentChunks(clamped)).isLessThan(1000);
        assertThat(clamped).contains("\"content\":\"about. \"");
    }

    /**
     * The pace: the profile's latency plus the prompt's prefill before the first token, then one token per decode
     * interval, at the speed for the prompt's size: the first point below it, interpolated between points, the last above.
     */
    @Test
    void aCompletionIsPacedAtTheProfilesSpeedForThePromptsSize() throws IOException {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        complete(server, leaseId, chatRequest(400, 2, false));
        // 100 tokens, below the first point (800 prefill, 40 decode tokens/s): 500 ms + 125 ms, then 25 ms a token
        assertThat(pauses).containsExactly(625L, 25L, 25L);
        pauses.clear();
        complete(server, leaseId, chatRequest(4 * 10240, 1, false));
        // 10240 tokens, halfway between 4096 (800, 40) and 16384 (600, 34): 700 and 37 tokens/s
        assertThat(pauses).containsExactly(500L + round(10240 * 1000.0 / 700), round(1000.0 / 37));
        pauses.clear();
        complete(server, leaseId, chatRequest(4 * 40000, 1, false));
        // 40000 tokens, above the last point (450, 28)
        assertThat(pauses).containsExactly(500L + round(40000 * 1000.0 / 450), round(1000.0 / 28));
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }

    private static void sleepQuietly(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
