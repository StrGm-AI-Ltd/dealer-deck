package com.strgmai.deck.stub.service;

import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.api.model.WorkerState.IDLE;
import static com.strgmai.deck.api.model.WorkerState.LEASED;
import static java.lang.Math.round;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.api.model.WorkerState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.LeaseReduction;
import com.strgmai.deck.model.OfferedProfile.Quantization;
import com.strgmai.deck.model.OfferedProfile.SpeedPoint;
import com.strgmai.deck.model.ServerState.Worker;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.stub.config.StubProperties;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The simulated local DECK server: its workers and profiles, how a lease loads a profile onto its workers, and how a
 * completion is paced. The server's pauses are recorded instead of slept, so every simulated duration is checked
 * exactly.
 */
@Tag("concurrency")
class StubServerTest {
    /** DEALER's key for the DECK server, as an {@link ApiKey}. */
    private static final ApiKey DECK_KEY = new ApiKey("deck-key-of-at-least-32-characters");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ModelProfileId SMALL_A = new ModelProfileId("small-a");
    private static final ModelProfileId SMALL_B = new ModelProfileId("small-b");
    private static final ModelProfileId LARGE = new ModelProfileId("large");
    private static final int POLL_MILLIS = 7;
    /** The large profile's load at time factor 1. No other pause lasts that long. */
    private static final long LARGE_LOAD_MILLIS = 6000;
    /** The profiles that the stub's own deployment migrations insert. */
    private static final List<ModelProfile> STUB_PROFILES = List.of(
            stubProfile(LARGE, 131072, Duration.ofMillis(LARGE_LOAD_MILLIS)),
            stubProfile(SMALL_A, 32768, Duration.ofSeconds(3)),
            stubProfile(SMALL_B, 32768, Duration.ofSeconds(3)));

    private final List<Long> pauses = new CopyOnWriteArrayList<>();
    private final ModelProfileRepository modelProfileRepository = repositoryOffering(STUB_PROFILES);
    private final StubServer server = stub(1.0, 60);

    private StubServer stub(final double timeFactor, final int loadingWaitSeconds) {
        return new StubServer(
                new DeckProperties(new ServerName("stub"), DECK_KEY, 30),
                new StubProperties(timeFactor, loadingWaitSeconds, POLL_MILLIS),
                modelProfileRepository,
                JSON,
                pauses::add
        );
    }

    /** A stub whose database offers {@code profiles}. */
    private StubServer stubOffering(final List<ModelProfile> profiles) {
        return new StubServer(
                new DeckProperties(new ServerName("stub"), DECK_KEY, 30),
                new StubProperties(1.0, 60, POLL_MILLIS),
                repositoryOffering(profiles),
                JSON,
                pauses::add
        );
    }

    private static OfferedProfile offeredProfile(
            final StubServer stub,
            final ModelProfileId profileId
    ) {
        return stub.modelProfiles().profiles().stream()
                .filter(profile -> profile.id().equals(profileId))
                .findFirst()
                .orElseThrow();
    }

    private static ModelProfile stubProfile(
            final ModelProfileId profileId,
            final int contextWindow,
            final Duration loadingTime
    ) {
        final var modelName = new ModelName("stub/" + profileId);
        return new ModelProfile(
                profileId,
                modelName,
                contextWindow,
                loadingTime,
                null,
                modelName,
                TokenPrices.NONE,
                null
        );
    }

    private static ModelProfileRepository repositoryOffering(final List<ModelProfile> profiles) {
        final var repository = mock(ModelProfileRepository.class);
        offer(repository, profiles);
        return repository;
    }

    /** {@code repository} now offers {@code profiles}, and no other. */
    private static void offer(
            final ModelProfileRepository repository,
            final List<ModelProfile> profiles
    ) {
        when(repository.profilesOnOffer(any())).thenReturn(profiles);
        when(repository.profileOnOffer(any(), any())).thenAnswer(invocation -> profiles.stream()
                .filter(profile -> profile.id().equals(invocation.getArgument(0)))
                .findFirst());
    }

    private static ChatRequest chatRequest(
            final int promptChars,
            final int maxTokens,
            final boolean includeUsage
    ) {
        return ChatRequest.parse(
                """
                {"stream": true, "max_tokens": %s, "stream_options": {"include_usage": %s}, \
                "messages": [{"role": "user", "content": "%s"}]}\
                """.formatted(maxTokens, includeUsage, "x".repeat(promptChars)),
                JSON
        );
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

    private LeaseId lease(final ModelProfileId profileId, final String session) {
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
        assertThat(profiles.implementation()).isEqualTo(STUB);
        // by name, as the database lists them
        assertThat(profiles.profiles())
                .extracting(OfferedProfile::id)
                .containsExactly(LARGE, SMALL_A, SMALL_B);
        final var smallA = offeredProfile(server, SMALL_A);
        assertThat(smallA.leaseReductions()).containsExactly(new LeaseReduction(LARGE, 1));
        assertThat(smallA.readiness()).isEqualTo(LOADED);
        assertThat(smallA.quantization()).isEqualTo(new Quantization("q4_k_m", 4.0));
        assertThat(smallA.prices().inputPerMTok()).isZero();
        assertThat(smallA.maxLeases()).isEqualTo(1);
        assertThat(smallA.loadingTimeMs()).isEqualTo(3000);
        final var large = offeredProfile(server, LARGE);
        assertThat(large.leaseReductions())
                .containsExactly(new LeaseReduction(SMALL_A, 1), new LeaseReduction(SMALL_B, 1));
        assertThat(large.readiness()).isEqualTo(UNLOADED);
        assertThat(large.contextWindow()).isEqualTo(131072);
    }

    @Test
    void onlyTheProfilesOnOfferAreOfferedAndLeased() {
        final var stub = stubOffering(List.of(stubProfile(SMALL_A, 32768, Duration.ofSeconds(3))));
        assertThat(stub.modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .containsExactly(SMALL_A);
        assertThat(offeredProfile(stub, SMALL_A).leaseReductions()).isEmpty();
        assertThatThrownBy(() -> stub.acquireLease(LARGE, new SessionRef("agent-a/s-1")))
                .isInstanceOf(UnknownProfileException.class);
    }

    @Test
    void aProfileWhoseHardwareTheStubDoesntSimulateIsAnError() {
        final var stub = stubOffering(
                List.of(stubProfile(new ModelProfileId("medium"), 65536, Duration.ofSeconds(4)))
        );
        assertThatThrownBy(stub::modelProfiles)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("medium");
    }

    @Test
    void aProfileWithoutALoadStepLoadsAtOnce() {
        final var largeWithoutLoad = new ModelProfile(
                LARGE,
                new ModelName("stub/large"),
                131072,
                null,
                null,
                new ModelName("stub/large"),
                TokenPrices.NONE,
                null
        );
        final var stub = stubOffering(List.of(largeWithoutLoad));
        assertThat(offeredProfile(stub, LARGE).loadingTimeMs()).isNull();
        final var leaseId = stub.acquireLease(LARGE, new SessionRef("agent-a/s-1")).lease().id();
        await().until(() -> stub.lease(leaseId).state() == READY);
        assertThat(pauses).containsExactly(0L);
    }

    @Test
    void aLeaseCostsItsProfilesPricesAndTheSpendAddsThemUp() throws IOException {
        final var prices = new TokenPrices(1.0, 0, 2.0);
        final var pricedSmallA = new ModelProfile(
                SMALL_A,
                new ModelName("stub/small-a"),
                32768,
                Duration.ofSeconds(3),
                null,
                new ModelName("stub/small-a"),
                prices,
                null
        );
        final var stub = stubOffering(List.of(pricedSmallA));
        assertThat(offeredProfile(stub, SMALL_A).prices().outputPerMTok()).isEqualTo(2.0);
        final var leaseId = stub.acquireLease(SMALL_A, new SessionRef("agent-a/s-1")).lease().id();
        complete(stub, leaseId, chatRequest(400, 10, false));
        final var usage = stub.lease(leaseId).usage();
        assertThat(stub.state().spendUsd())
                .isEqualTo(
                        prices.costUsd(
                                usage.promptTokens(),
                                usage.cachedTokens(),
                                usage.completionTokens()
                        )
                )
                .isPositive();
    }

    /** A faster stub advertises faster speeds and shorter loads, so DEALER plans with the times that it will see. */
    @Test
    void theTimeFactorScalesTheAdvertisedSpeedsAndLoads() {
        final var smallA = offeredProfile(stub(0.5, 60), SMALL_A);
        assertThat(smallA.loadingTimeMs()).isEqualTo(1500);
        assertThat(smallA.speeds().getFirst()).isEqualTo(new SpeedPoint(4096, 1600, 80));
    }

    @Test
    void aLeaseOnALoadedProfileIsReadyAndTakesItsWorker() {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        assertThat(server.lease(leaseId).state()).isEqualTo(READY);
        assertThat(offeredProfile(server, SMALL_A).activeLeases()).isEqualTo(1);
        assertThat(server.state().workers())
                .containsExactly(
                        new Worker("w1", "small-a", LEASED),
                        new Worker("w2", "small-b", IDLE)
                );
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

    /**
     * A lease keeps the profile that it was granted for. Once that profile leaves the offer, the lease still holds its
     * worker, and nothing else breaks.
     */
    @Test
    void aLeasedProfileThatLeavesTheOfferStillHoldsItsWorker() {
        final var smallA = lease(SMALL_A, "agent-a/s-1");
        offer(modelProfileRepository, STUB_PROFILES.stream()
                .filter(profile -> !profile.id().equals(SMALL_A))
                .toList());

        assertThatThrownBy(() -> lease(LARGE, "agent-b/s-1"))
                .isInstanceOfSatisfying(LeaseConflictException.class, conflict -> assertThat(conflict.blockers()).containsExactly(smallA));
        assertThat(server.state().workers())
                .filteredOn(worker -> worker.id().equals("w1"))
                .extracting(Worker::state)
                .containsExactly(LEASED);
    }

    @Test
    void anUnknownProfileIsRefused() {
        assertThatThrownBy(() -> lease(new ModelProfileId("none"), "agent-a/s-1"))
                .isInstanceOf(UnknownProfileException.class);
    }

    /**
     * A lease on an unloaded profile loads the profile onto its workers, then becomes ready. The profiles that the
     * workers held are unloaded.
     */
    @Test
    void aLeaseOnAnUnloadedProfileLoadsItFirst() {
        final var loadGate = new CountDownLatch(1);
        final var gatedStub = new StubServer(
                new DeckProperties(new ServerName("stub"), DECK_KEY, 30),
                new StubProperties(1.0, 60, POLL_MILLIS),
                modelProfileRepository,
                JSON,
                millis -> {
                    pauses.add(millis);
                    if (millis == LARGE_LOAD_MILLIS) {
                        awaitQuietly(loadGate);
                    }
                });
        final var leaseId = gatedStub.acquireLease(LARGE, new SessionRef("vip/v-1")).lease().id();
        assertThat(gatedStub.lease(leaseId).state()).isEqualTo(LeaseState.LOADING);
        assertThat(gatedStub.state().workers())
                .extracting(Worker::state)
                .containsOnly(WorkerState.LOADING);
        assertThat(gatedStub.state().workers())
                .extracting(Worker::loadedProfile)
                .containsOnly("loading large");
        loadGate.countDown();
        await()
                .atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(gatedStub.lease(leaseId).state()).isEqualTo(READY));
        assertThat(gatedStub.state().workers())
                .containsExactly(
                        new Worker("w1", "large", LEASED),
                        new Worker("w2", "large", LEASED)
                );
        assertThat(gatedStub.modelProfiles().profiles())
                .extracting(OfferedProfile::id, OfferedProfile::readiness)
                .containsExactly(
                        tuple(LARGE, LOADED),
                        tuple(SMALL_A, UNLOADED),
                        tuple(SMALL_B, UNLOADED)
                );
        assertThat(pauses).contains(LARGE_LOAD_MILLIS);
    }

    /**
     * A completion's first token waits for the lease to load, by polling. Then it waits for the time to the first
     * token.
     */
    @Test
    void aCompletionOnALoadingLeaseWaitsForTheLoad() throws Exception {
        final var loadGate = new CountDownLatch(1);
        final var gatedStub = new StubServer(
                new DeckProperties(new ServerName("stub"), DECK_KEY, 30),
                new StubProperties(1.0, 60, POLL_MILLIS),
                modelProfileRepository,
                JSON,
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
            final var completion = executor.submit(
                    () -> complete(gatedStub, leaseId, chatRequest(40, 3, false))
            );
            await()
                    .atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(pauses).contains((long) POLL_MILLIS));
            assertThat(completion.isDone()).isFalse();
            loadGate.countDown();
            assertThat(contentChunks(completion.get())).isEqualTo(3);
        }
    }

    /**
     * If a lease is still loading when the wait times out, its request streams anyway. The stub doesn't hold a request
     * forever.
     */
    @Test
    void aCompletionStopsWaitingForALoadAfterTheLoadingWait() throws IOException {
        final var loadGate = new CountDownLatch(1);
        final var impatientStub = new StubServer(
                new DeckProperties(new ServerName("stub"), DECK_KEY, 30),
                new StubProperties(1.0, 0, POLL_MILLIS),
                modelProfileRepository,
                JSON,
                millis -> {
                    pauses.add(millis);
                    if (millis == LARGE_LOAD_MILLIS) {
                        awaitQuietly(loadGate);
                    }
                });
        final var leaseId = impatientStub.acquireLease(LARGE, new SessionRef("vip/v-1"))
                .lease()
                .id();
        assertThat(contentChunks(complete(impatientStub, leaseId, chatRequest(40, 2, false))))
                .isEqualTo(2);
        assertThat(pauses).doesNotContain((long) POLL_MILLIS);
        loadGate.countDown();
    }

    @Test
    void aCompletionIsItsTokensThenItsFinishItsUsageAndDone() throws IOException {
        final var leaseId = lease(SMALL_A, "agent-a/s-1");
        final var completion = complete(server, leaseId, chatRequest(400, 5, true));
        assertThat(contentChunks(completion)).isEqualTo(5);
        assertThat(completion)
                .contains("\"role\":\"assistant\",\"content\":\"Here \"")
                .contains("\"finish_reason\":\"stop\"")
                .contains("\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":5")
                .endsWith("data: [DONE]\n\n");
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
     * interval. Each speed is the speed for the prompt's size. If the prompt's size is below the first point, the speed
     * is the first point's speed. Between points, it's interpolated. Above the last point, it's the last point's speed.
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
