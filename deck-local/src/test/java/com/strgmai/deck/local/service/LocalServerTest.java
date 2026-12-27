package com.strgmai.deck.local.service;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Instant.now;
import static java.util.Objects.requireNonNull;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.api.model.Readiness;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.LeaseNotReadyException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.FakeModelInstanceRepository;
import com.strgmai.deck.service.FakeModelProfileRepository;
import com.strgmai.deck.service.FakeWorkerRepository;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.IpAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.TokenPrices;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.assertj.core.groups.Tuple;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/**
 * The LOCAL server, over in-memory fakes of its repositories, which their contract tests hold to the database's rules,
 * and simulated workers' programs: where a lease's instance goes, how it starts, fails and ends, and how reconciliation
 * brings DECK's records in line with the boards. {@code DeckLocalIntegrationTest} runs a lease on the real repositories.
 */
@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class LocalServerTest {
    /** DEALER's key for the DECK server, as an {@link ApiKey}. */
    private static final ApiKey DECK_KEY = new ApiKey("deck-key-of-at-least-32-characters");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** Longer than {@link #QUICK}: a lease ready within QUICK never waited a whole readiness interval of this length. */
    private static final Duration LONG_READINESS_INTERVAL = Duration.ofSeconds(5);
    private static final Duration QUICK = Duration.ofSeconds(1);
    private static final Duration READINESS_INTERVAL = Duration.ofMillis(10);
    /** Short, so a test that waits one out ends soon: a load here takes a few readiness intervals, a stop at most 50. */
    private static final Duration LOAD_TIMEOUT = Duration.ofMillis(500);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(1);
    /** The tests reconcile when they mean to: nothing schedules it here. */
    private static final Duration RECONCILE_INTERVAL = Duration.ofMinutes(10);
    private static final long GIB = 1L << 30;
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final WorkerId BOARD_2 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2")
    );
    private static final WorkerId BOARD_3 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f3")
    );
    /** 6 GiB: two fit on one board. */
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    /** 10 GiB: one per board. */
    private static final ModelProfileId LARGE = new ModelProfileId("boards/qwen3.8-27b");
    private static final ModelProfileId OTHER_LARGE = new ModelProfileId("boards/qwen3-30b");
    private static final ModelProfileId EXTERNAL = new ModelProfileId("nebius/qwen3-30b");
    /** 20 GiB: more than a board has, so only a split across both boards holds it. */
    private static final ModelProfileId HUGE = new ModelProfileId("boards/qwen4-35b-a3b");
    /** 40 GiB: more than both boards have together. */
    private static final ModelProfileId TOO_LARGE = new ModelProfileId("boards/qwen3-235b-a22b");
    private static final SessionRef SESSION_A = new SessionRef("agent-a/s-1");
    private static final SessionRef SESSION_B = new SessionRef("agent-b/s-1");
    private static final SessionRef SESSION_C = new SessionRef("agent-c/s-1");

    private final FakeWorkerPrograms workers = new FakeWorkerPrograms();
    private final FakeInferenceServerChats inferenceServerChats = new FakeInferenceServerChats();
    private final FakeModelProfileRepository profileRepository = new FakeModelProfileRepository();
    private final FakeWorkerRepository workerRepository = new FakeWorkerRepository();
    /** The instance records: a test that needs a call to fail, or to wait, puts its own here before it makes the server. */
    private FakeModelInstanceRepository modelInstanceRepository = new FakeModelInstanceRepository();
    /** The lifecycle's threads, which the class waits for after each test (#484). */
    @RegisterExtension
    final TrackedLifecycleThreads lifecycleThreads = new TrackedLifecycleThreads();
    private LocalServer server = newServer();

    private LocalServer newServer() {
        return newServer(READINESS_INTERVAL);
    }

    private LocalServer newServer(final Duration readinessInterval) {
        return new LocalServer(
                new DeckProperties(new ServerName("boards"), DECK_KEY, 30),
                new LocalProperties(
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1),
                        readinessInterval,
                        LOAD_TIMEOUT,
                        STOP_TIMEOUT,
                        Duration.ofSeconds(5),
                        Duration.ofMinutes(1),
                        RECONCILE_INTERVAL,
                        Duration.ofSeconds(90),
                        DataSize.ofGigabytes(1),
                        Map.of(LLAMA_CPP, "http://{address}/v1")
                ),
                profileRepository,
                workerRepository,
                modelInstanceRepository,
                workers,
                inferenceServerChats,
                lifecycleThreads,
                JSON
        );
    }

    @BeforeEach
    void startWithTwoBoardsAndThreeLocalProfiles() {
        offerProfile(SMALL, "qwen3-8b", 6 * GIB);
        offerProfile(LARGE, "qwen3.8-27b", 10 * GIB);
        offerProfile(OTHER_LARGE, "qwen3-30b", 10 * GIB);
        offerProfile(EXTERNAL, "Qwen/Qwen3-30B", null);
        addWorker(BOARD_1, "board-1", ACTIVE);
        addWorker(BOARD_2, "board-2", ACTIVE);
        server.reconcile();
    }

    @Test
    void aLeaseStartsAnInstanceOnABoardWithRoomAndIsReadyOnceItRuns(
            final CapturedOutput output
    ) {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        assertThat(lease.state()).isEqualTo(LOADING);
        awaitReady(lease.id());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        awaitLogged(
                output,
                ("Instance %s of %s is running on worker board-1 at 192.0.2.11:20000, "
                        + "after 0 s of waiting").formatted(instanceId, SMALL)
        );
        assertThat(workers.startRequests()).singleElement()
                .satisfies(startRequest -> {
                    assertThat(startRequest.role()).isEqualTo(MAIN);
                    // a LOCAL profile's upstream model name is its workers' name for the model (D403)
                    assertThat(startRequest.model()).isEqualTo(new WorkerModelName("qwen3-8b"));
                    assertThat(startRequest.contextWindow()).isEqualTo(32768);
                    assertThat(startRequest.share()).isEqualTo(Share.WHOLE);
                    assertThat(startRequest.helpers()).isEmpty();
                });
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> {
                    assertThat(instance.state()).isEqualTo(RUNNING);
                    assertThat(instance.address()).isNotNull();
                    assertThat(instance.parts()).containsExactly(onBoard1());
                });
        assertThat(offered(SMALL).readiness()).isEqualTo(LOADED);
        assertThat(offered(SMALL).activeLeases()).isEqualTo(1);
    }

    /**
     * Until its first reconciliation a server knows no workers, and refuses every lease; that reconciliation runs once
     * Spring has made every singleton, before the web server starts, so the first lease finds the workers (#408).
     */
    @Test
    void theFirstReconciliationRunsBeforeTheServerServes(final CapturedOutput output) {
        server = newServer();
        assertThatThrownBy(() -> server.acquireLease(SMALL, SESSION_A))
                .isInstanceOf(LeaseConflictException.class);

        server.afterSingletonsInstantiated();

        assertThat(output.getOut()).contains("Reconciled with 2 of 2 workers before serving: 0 live instances");
        awaitReady(server.acquireLease(SMALL, SESSION_A).lease().id());
    }

    @Test
    void anInstanceWhoseLeaseEndedServesTheNextLeaseAtOnce() {
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();

        assertThat(second.state()).isEqualTo(READY);
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.lastUsedAt()).isNotNull());
    }

    /**
     * A session's next lease takes the free instance it used last, whose cache may still hold its prompt, rather than the
     * one unused longest (#171).
     */
    @Test
    void aLeaseTakesTheFreeInstanceItsSessionUsedLast() throws IOException {
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        final var second = server.acquireLease(SMALL, SESSION_B).lease();
        awaitReady(first.id());
        awaitReady(second.id());
        server.releaseLease(first.id());
        server.releaseLease(second.id());

        final var next = server.acquireLease(SMALL, SESSION_B).lease();
        chat(next.id());

        assertThat(next.state()).isEqualTo(READY);
        assertThat(inferenceServerChats.chatTargets()).singleElement()
                .extracting(FakeInferenceServerChats.ChatTarget::workerName)
                .isEqualTo(new WorkerName("board-2"));
    }

    /** A new instance goes on the board with the fewest instances, though the first board still has room for it (#171). */
    @Test
    void aNewInstanceGoesOnTheBoardWithTheFewestInstances() {
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(boardsRunning(SMALL)).containsExactlyInAnyOrder(BOARD_1, BOARD_2);
    }

    /** A board that reads less memory really free than DECK's plan has gets no instance it can't hold (D408). */
    @Test
    void aBoardThatReadsLessFreeMemoryThanPlannedGetsNoInstanceItCantHold() {
        workers.reportFreeMemory(BOARD_1, free(4));
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
    }

    /**
     * A board found fuller than its last reading when the start reads it afresh isn't used for that lease, which goes to
     * the other board rather than failing (D408, D411).
     */
    @Test
    void aBoardFullerThanItsLastReadingIsSkippedAndTheLeaseGoesToAnother(
            final CapturedOutput output
    ) {
        workers.reportFreeMemory(BOARD_1, free(2));

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(output.getOut()).contains(
                "Lease " + lease.id() + " on boards/qwen3-8b goes to worker board-2: "
                        + "worker board-1 has 2147483648 bytes really free, "
                        + "and 0 to free by stopping idle instances, "
                        + "less than the 6442450944 needed"
        );
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
    }

    /** A lease fails only when no board really has room for it, and nothing is started (D411). */
    @Test
    void aLeaseFailsWhenNoBoardReallyHasRoom(final CapturedOutput output) {
        workers.reportFreeMemory(BOARD_1, free(2));
        workers.reportFreeMemory(BOARD_2, free(3));

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitLogged(
                output,
                "Lease %s on %s failed: no worker can take it now".formatted(lease.id(), SMALL)
        );
        assertThat(workers.startRequests()).isEmpty();
        awaitNoLiveInstances();
    }

    /**
     * Idle instances aren't stopped to make room on a board whose fresh reading, crediting what they'd free, falls short:
     * they'd be lost for nothing (#435's review).
     */
    @Test
    void idleInstancesArentStoppedForABoardThatCantTakeTheLeaseAnyway() {
        disable(BOARD_2);
        final var idleLater = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(idleLater.id());
        server.releaseLease(idleLater.id());
        workers.reportFreeMemory(BOARD_1, free(3));

        final var lease = server.acquireLease(LARGE, SESSION_B).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.stopped()).isEmpty();
    }

    /** A board still short once its idle instances have stopped is skipped too, and the lease fails with no board left. */
    @Test
    void aBoardStillShortOnceItsIdleInstancesStopIsSkipped() {
        disable(BOARD_2);
        final var idleLater = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(idleLater.id());
        server.releaseLease(idleLater.id());
        workers.reportFreeMemory(BOARD_1, free(5));

        final var lease = server.acquireLease(LARGE, SESSION_B).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.stopped()).hasSize(1);
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** A board whose fresh reading fails at the start isn't used for that lease, which goes to another board (D411). */
    @Test
    void aBoardWhoseFreshReadingFailsIsSkipped(final CapturedOutput output) {
        workers.failStatus(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
        assertThat(output.getOut()).contains(
                "Lease " + lease.id() + " on boards/qwen3-8b goes to worker board-2: "
                        + "worker board-1 gave no reading of its free memory"
        );
    }

    /**
     * A lease that ends before its start takes its board's turn leaves nothing to place when the board falls short. Each
     * start runs on a thread of its own, so the test waits for the first to hold the turn before the second asks (#481).
     */
    @Test
    void aLeaseThatEndsBeforeItsBoardsTurnStartsNothing(final CapturedOutput output) {
        disable(BOARD_2);
        workers.simulateMemory(BOARD_1, gib(20), gib(6));
        server.reconcile();
        workers.simulateMemory(BOARD_1, gib(10), gib(6));
        // both leases are placed by the reading of 20 GiB: each start's fresh reading is held until the test releases it
        workers.holdStatusReplies();
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        // a start reads its board only in its turn, and nothing else reads it here: once the first start's reading is
        // held, that start holds board 1's turn
        await().atMost(WAIT).until(() -> workers.heldStatusReads() == 1);
        final var waiting = server.acquireLease(SMALL, SESSION_B).lease();

        server.releaseLease(waiting.id());
        workers.releaseStatusReplies();

        awaitReady(first.id());
        awaitLogged(output, "isn't started: its lease ended before its worker could take it");
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** A one-board instance goes only on a board whose report says its model's files are there (D419). */
    @Test
    void aOneBoardInstanceGoesOnlyOnABoardHoldingItsModelsFiles() {
        workers.loseModelFiles(BOARD_1);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
    }

    /**
     * The opening case of #460: only board 2 holds Qwen4's files. The split's MAIN part goes there, though board 1 has
     * more free memory, and board 1 takes the HELPER part, which needs no file (D419, D421).
     */
    @Test
    void aSplitsMainPartGoesOnTheBoardHoldingTheFilesThoughAnotherHasMoreFreeMemory() {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.loseModelFiles(BOARD_1);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.parts())
                        .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                        .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER)));
    }

    /**
     * A profile whose model's files no board holds is hidden, and the log says why, once; once a reading shows the
     * files on a board, it's offered again, and the log says so (D419).
     */
    @Test
    void aProfileNoBoardHoldsTheFilesOfIsHiddenUntilOneDoes(final CapturedOutput output) {
        workers.loseModelFiles(BOARD_1);
        workers.loseModelFiles(BOARD_2);
        server.reconcile();

        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(SMALL, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);
        final var warning = "Profile " + SMALL + " isn't offered: no active worker that runs "
                + "LLAMA_CPP, by its own report and the deployment's record, holds the files of qwen3-8b";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);

        workers.restoreModelFiles(BOARD_2);
        server.reconcile();

        assertThat(offered(SMALL).id()).isEqualTo(SMALL);
        assertThat(output.getOut()).contains("Profile " + SMALL + " is offered again");
    }

    /** A board whose program reports running no engine, as one older than 0.4.0 does, takes no part (D421). */
    @Test
    void aBoardWhoseProgramReportsNoEngineTakesNoPart() {
        workers.reportNoEngines(BOARD_1);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
    }

    /**
     * A profile with an instance running stays offered though no board reports its files any more, so a new lease
     * reuses the loaded model (D423).
     */
    @Test
    void aProfileWithARunningInstanceStaysOfferedThoughNoBoardReportsItsFiles() {
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());
        workers.loseModelFiles(BOARD_1);
        workers.loseModelFiles(BOARD_2);
        server.reconcile();

        final var next = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(next.id());
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** A LOCAL profile whose upstream model name can't be a worker's is hidden, and the log says why, once (D403). */
    @Test
    void aProfileWhoseModelNameCantBeAWorkersIsHiddenWithOneWarning(final CapturedOutput output) {
        final var oddlyNamed = new ModelProfileId("boards/odd");
        offerProfile(oddlyNamed, "org/model", 6 * GIB);

        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(oddlyNamed, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);
        final var warning = "Profile boards/odd isn't offered: its upstream model name, org/model, "
                + "can't be a worker's model name";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
    }

    /**
     * A profile hidden though a board holds its files, since the boards that run its engine can't hold it even split,
     * is warned about once, and never said to be offered again while it stays hidden (D421).
     */
    @Test
    void aProfileHiddenThoughABoardHoldsItsFilesIsWarnedOnceAndNotCalledOfferedAgain(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportNoEngines(BOARD_2);
        server.reconcile();

        server.modelProfiles();
        server.modelProfiles();
        assertThatThrownBy(() -> server.acquireLease(HUGE, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);
        final var warning = "Profile " + HUGE + " isn't offered: "
                + "the workers that may run LLAMA_CPP";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
        assertThat(output.getOut()).doesNotContain("Profile " + HUGE + " is offered again");
    }

    /**
     * A profile that only a board without its files could hold alone isn't split: it's hidden until DECK can copy the
     * files there, and the log says why, once (D420).
     */
    @Test
    void aProfileOnlyABoardWithoutItsFilesCouldHoldAloneIsHiddenWithOneWarning(
            final CapturedOutput output
    ) {
        final var mediumProfile = new ModelProfileId("boards/qwen3-14b");
        offerProfile(mediumProfile, "qwen3-14b", 10 * GIB);
        addWorker(BOARD_3, "board-3", gib(8));
        workers.loseModelFiles(BOARD_1);
        workers.loseModelFiles(BOARD_2);
        server.reconcile();

        server.modelProfiles();
        server.modelProfiles();
        assertThatThrownBy(() -> server.acquireLease(mediumProfile, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);
        final var warning = "Profile boards/qwen3-14b isn't offered: a worker that may run LLAMA_CPP "
                + "could hold it alone, but none holding the files of qwen3-14b could";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
    }

    /** A board that gives no reading of its free memory gets no start, logged once each way (D411). */
    @Test
    void aBoardThatGivesNoReadingGetsNoStart(final CapturedOutput output) {
        workers.failStatus(BOARD_1);
        server.reconcile();
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());
        workers.restoreStatus(BOARD_1);
        server.reconcile();

        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
        final var noReading = "Worker board-1 gives no reading of its free memory or its models, "
                + "so DECK starts nothing there until it does";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(noReading), -1)).hasSize(2);
        final var readingAgain =
                "Worker board-1 gives a reading of its free memory and its models again";
        assertThat(output.getOut()).contains(readingAgain);
    }

    /** A full board reads no free memory, which is an answer: reconciliation goes on, and the lease goes elsewhere (#435's review). */
    @Test
    void aFullBoardThatReadsNoFreeMemoryLeavesEverythingElseWorking() {
        workers.reportFreeMemory(BOARD_1, free(0));
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
    }

    /** A board that stops giving its reading once an instance runs leaves the instance running and its lease ready. */
    @Test
    void aReadingThatFailsOnceAnInstanceRunsLeavesItRunning() {
        workers.failStatusAfter(BOARD_1, 1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .extracting(ModelInstance::state)
                .isEqualTo(RUNNING);
    }

    /**
     * A board takes one start at a time: a second start waits until the first has run, then checks a fresh reading, which
     * counts the first instance once, so both run on the one board (D411).
     */
    @Test
    void aSecondStartOnABoardWaitsForTheFirstAndChecksAFreshReading() {
        disable(BOARD_2);
        workers.simulateMemory(BOARD_1, gib(14), gib(6));
        workers.pollsToLoad = 5;
        server.reconcile();

        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        final var second = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(first.id());
        awaitReady(second.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_1, BOARD_1);
        assertThat(workers.startRequests()).hasSize(2);
    }

    /**
     * Without turns, a second start's fresh reading, taken while the first instance still loads, would count only part of
     * it, and both would start on a board with room for one. In turn, the start that takes the board's turn second reads
     * the board once the other's instance runs, and falls short (D411). Each start runs on a thread of its own, so either
     * may take the turn first (#439).
     */
    @Test
    void aSecondStartInItsTurnCountsAllOfTheFirstInstance() {
        disable(BOARD_2);
        workers.simulateMemory(BOARD_1, gib(20), gib(6));
        server.reconcile();
        workers.simulateMemory(BOARD_1, gib(10), gib(6));
        workers.pollsToLoad = 5;
        // both leases are placed by the reading of 20 GiB before either start reads the board afresh
        workers.holdStatusReplies();

        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        final var second = server.acquireLease(SMALL, SESSION_B).lease();
        workers.releaseStatusReplies();

        await().atMost(WAIT).untilAsserted(() -> assertThat(List.of(
                server.lease(first.id()).state(),
                server.lease(second.id()).state()
        )).containsExactlyInAnyOrder(READY, EVICTED));
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** A board without room for a lease is passed over for one with room, when both have as many instances. */
    @Test
    void aBoardWithoutRoomForTheLeaseIsPassedOver() {
        awaitReady(server.acquireLease(LARGE, SESSION_A).lease().id());
        awaitReady(server.acquireLease(SMALL, SESSION_B).lease().id());

        awaitReady(server.acquireLease(SMALL, SESSION_C).lease().id());

        assertThat(boardsRunning(LARGE)).containsExactly(BOARD_1);
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2, BOARD_2);
    }

    /** Each board holds one 10 GiB lease: ending one of them makes room, so only one is named (#405). */
    @Test
    void withNoRoomLeftALeaseIsRefusedNamingTheFewestLeasesInTheWayOnOneBoard(
            final CapturedOutput output
    ) {
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        final var second = server.acquireLease(LARGE, SESSION_B).lease();
        awaitReady(first.id());
        awaitReady(second.id());

        assertThatThrownBy(() -> server.acquireLease(OTHER_LARGE, SESSION_C))
                .isInstanceOf(LeaseConflictException.class)
                .hasMessage("No worker has room for " + OTHER_LARGE)
                .extracting(exception -> ((LeaseConflictException) exception).blockers())
                .asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactly(first.id());
        assertThat(output.getOut()).contains(
                "Lease on %s for %s refused: no worker has room for %s bytes with LLAMA_CPP; the leases whose end would make room: [%s]"
                        .formatted(OTHER_LARGE, SESSION_C, 10 * GIB, first.id())
        );
    }

    /** A profile not even a split across both boards could hold is hidden, and the log says why, once (#405). */
    @Test
    void aProfileTooLargeEvenSplitAcrossTheBoardsIsHiddenWithOneWarning(final CapturedOutput output) {
        offerProfile(TOO_LARGE, "qwen3-235b-a22b", 40 * GIB);

        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(TOO_LARGE, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);

        final var warning = ("Profile %s isn't offered: it needs %s bytes of memory with LLAMA_CPP, "
                + "more than the active workers running it have, even split across them")
                .formatted(TOO_LARGE, 40 * GIB);
        assertThat(output.getOut()).contains("WARN").contains(warning);
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
        // until reconciliation has found the workers, none is hidden for its size
        assertThat(newServer().modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .contains(TOO_LARGE);
    }

    /**
     * A profile no board can hold alone is offered, since a split across both boards could hold it (D409), with no
     * warning. A lease on it is loading, and its profile unloaded, until the split's MAIN part runs, after its HELPER.
     */
    @Test
    void aLeaseOnAProfileOnlyASplitCanHoldIsLoadingUntilItsSplitInstanceRuns(final CapturedOutput output) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        // the boards' configurations have the model now, and reconciliation reads it
        server.reconcile();
        assertThat(offered(HUGE).readiness()).isEqualTo(UNLOADED);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        assertThat(lease.state()).isEqualTo(LOADING);
        awaitReady(lease.id());
        assertThat(workers.startRequests())
                .extracting(startRequest -> startRequest.role())
                .containsExactly(HELPER, MAIN);
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> {
                    assertThat(instance.state()).isEqualTo(RUNNING);
                    assertThat(instance.parts())
                            .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                            .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_2, HELPER));
                });
        assertThat(offered(HUGE).readiness()).isEqualTo(LOADED);
        awaitThreadsEnded();
        assertThat(output.getOut()).doesNotContain("Profile %s isn't offered".formatted(HUGE));
    }

    /** A stopping instance keeps its memory until it's gone, as on a real board: the new one waits for it. */
    @Test
    void anIdleInstanceIsStoppedAndWaitedForToMakeRoom() {
        workers.pollsToStop = 3;
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        final var idleId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.releaseLease(first.id());

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(workers.startRequests()).hasSize(2);
        assertThat(stateOf(idleId)).isEqualTo(STOPPED);
    }

    @Test
    void anIdleInstanceIsStoppedToMakeRoom() {
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        final var idleId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.releaseLease(first.id());

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(workers.stopped()).containsExactly(idleId);
        assertThat(stateOf(idleId)).isEqualTo(STOPPED);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::profileId)
                .containsExactly(OTHER_LARGE);
    }

    /** The worker is asked at once whether a started instance runs: one that does needn't wait a readiness interval. */
    @Test
    void anInstanceRunningAtTheFirstQuestionReadiesItsLeaseWithoutWaitingAReadinessInterval() {
        server = newServer(LONG_READINESS_INTERVAL);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        await().atMost(QUICK).until(() -> server.lease(lease.id()).state() == READY);
    }

    /** The worker is asked at once whether a stopped instance has gone: one that has needn't wait a readiness interval. */
    @Test
    void anIdleInstanceGoneAtTheFirstQuestionMakesRoomWithoutWaitingAReadinessInterval() {
        server = newServer(LONG_READINESS_INTERVAL);
        workers.pollsToStop = 0;
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        await().atMost(QUICK).until(() -> server.lease(second.id()).state() == READY);
    }

    @Test
    void anInstanceThatFailsToLoadFailsItsLeaseAndIsStopped() {
        workers.failNextLoad(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
        assertThat(workers.stopped()).hasSize(1);
        assertThat(workers.runningOn(BOARD_1)).isEmpty();
    }

    @Test
    void aWorkerThatWontStartAnInstanceFailsItsLease() {
        workers.refuseStarts(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
    }

    /**
     * A board that refuses a split's HELPER start ends that split and its lease (D416). It's kept out of the profile's
     * HELPER parts only (D424): the next split helps from another board, and the board that refused still takes the
     * MAIN part once it's the board left with the most room.
     */
    @Test
    void aBoardThatRefusesAHelperStartIsKeptOutOfTheProfilesHelperPartsOnly(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        addWorker(BOARD_3, "board-3", gib(14));
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        workers.reportFreeMemory(BOARD_3, free(10));
        server.reconcile();
        workers.refuseHelperStarts(BOARD_2);

        final var refused = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(refused.id(), EVICTED);
        awaitNoLiveInstances();
        final var helped = server.acquireLease(HUGE, SESSION_B).lease();
        awaitReady(helped.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_3, HELPER));

        disable(BOARD_1);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.liveModelInstances().isEmpty();
        });
        final var ledByTheBoardThatRefused = server.acquireLease(HUGE, SESSION_C).lease();

        awaitReady(ledByTheBoardThatRefused.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_3, HELPER));
        awaitThreadsEnded();
        assertThat(output.getOut()).containsOnlyOnce("refused to start");
    }

    /**
     * A model that one board could hold alone is split over the others once every such board has refused its MAIN
     * part (D419, D424). The board that refused may still help, so the split takes it as a helper.
     */
    @Test
    void aModelOneBoardCouldHoldIsSplitOnceThatBoardRefusedItsMainPart() {
        disable(BOARD_2);
        addWorker(BOARD_3, "board-3", gib(8));
        server.reconcile();
        workers.refuseStarts(BOARD_1);

        final var refused = server.acquireLease(LARGE, SESSION_A).lease();

        awaitState(refused.id(), EVICTED);
        awaitNoLiveInstances();
        final var split = server.acquireLease(LARGE, SESSION_B).lease();

        awaitReady(split.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_3, MAIN), tuple(BOARD_1, HELPER));
    }

    /**
     * A worker whose model files went missing since DECK last read its report is skipped in its turn, where its report
     * is read afresh, before anything starts (D419): with no other worker, the lease fails, and the profile is hidden
     * until a reading shows the files back; then the next lease starts on the same worker, which was never refused
     * (D422).
     */
    @Test
    void aWorkerWhoseFilesWentMissingSinceItsReportIsSkippedInItsTurn(final CapturedOutput output) {
        disable(BOARD_2);
        workers.loseModelFiles(BOARD_1);
        final var failedLease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitState(failedLease.id(), EVICTED);
        awaitLogged(
                output,
                ("Lease %s on %s failed: no worker can take it now; the last one tried: "
                        + "worker board-1 no longer holds the files of qwen3-8b")
                        .formatted(failedLease.id(), SMALL)
        );
        awaitNoLiveInstances();
        assertThat(workers.startRequests()).isEmpty();
        assertThatThrownBy(() -> server.acquireLease(SMALL, SESSION_B))
                .isInstanceOf(UnknownProfileException.class);
        workers.restoreModelFiles(BOARD_1);
        server.reconcile();

        final var nextLease = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(nextLease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_1);
        awaitThreadsEnded();
        assertThat(output.getOut()).doesNotContain("refused to start");
    }

    /**
     * A worker that refuses a main start for want of the model's files, though its report had them a moment before,
     * isn't refused: the lease goes to another worker rather than fail (D422).
     */
    @Test
    void aMainStartRefusedForFilesGoneSinceTheReportMovesItsLease(final CapturedOutput output) {
        workers.loseModelFilesSinceTheReport(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Worker board-1 doesn't hold the files of qwen3-8b")
                .contains("goes to worker board-2")
                .doesNotContain("refused to start");
    }

    /**
     * A split whose MAIN start is refused for want of the files, though its worker's report had them, gets another
     * split with that worker helping (D421, D425): on two boards the same lease runs with the roles swapped, rather
     * than fail.
     */
    @Test
    void aSplitWhoseMainStartIsRefusedForFilesGoneOnTwoBoardsRunsWithThatBoardHelping(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances())
                .filteredOn(instance -> instance.state() == RUNNING)
                .singleElement()
                .satisfies(instance -> assertThat(instance.parts())
                        .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                        .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER)));
        assertThat(output.getOut())
                .contains("Worker board-1 doesn't hold the files of qwen4-35b-a3b");
    }

    /**
     * A lease whose MAIN start every board refuses for want of the files, though their reports had them, fails once
     * each board has been tried once. The boards tried stay left out of its placements, so they can't pass the lease
     * back and forth (D425).
     */
    @Test
    void aLeaseWhoseStartEveryBoardRefusesForFilesGoneFailsOnceEachIsTried(
            final CapturedOutput output
    ) {
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.loseModelFilesSinceTheReport(BOARD_2);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .containsOnlyOnce("Worker board-1 doesn't hold the files of qwen3-8b")
                .containsOnlyOnce("Worker board-2 doesn't hold the files of qwen3-8b")
                .contains("failed: no new instance of it fits the workers left");
        assertThat(workers.startRequests()).isEmpty();
    }

    /**
     * A split lease whose MAIN start each board refuses in turn, for want of the files, fails once each board has been
     * tried in the MAIN part: a board that refused stays out of that part, though it may still help (D425).
     */
    @Test
    void aSplitLeaseWhoseMainStartEveryBoardRefusesForFilesGoneFails(final CapturedOutput output) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.loseModelFilesSinceTheReport(BOARD_2);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .containsOnlyOnce("Worker board-1 doesn't hold the files of qwen4-35b-a3b")
                .containsOnlyOnce("Worker board-2 doesn't hold the files of qwen4-35b-a3b")
                .contains("failed: no new instance of it fits the workers left");
    }

    /**
     * A board's link goes down after its reading, and the board refuses a split's helper. The board isn't refused the
     * profile: the lease goes to a split without that board, in any part (D429). The helper was the first part asked,
     * so nothing of the split ran. No board is asked to stop anything, though board 1 wouldn't answer. The record goes
     * from STARTING to STOPPED (§15.32).
     */
    @Test
    void aSplitPartRefusedForALinkDownSinceTheReadingMovesItsLeaseToASplitWithoutThatBoard(
            final CapturedOutput output
    ) {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        addWorker(BOARD_3, "board-3", gib(14));
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        workers.reportFreeMemory(BOARD_3, free(10));
        server.reconcile();
        workers.takeLinkDownSinceTheReading(BOARD_2);
        workers.refuseStops(BOARD_1);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_3, HELPER));
        assertThat(workers.stopRequestWorkers()).isEmpty();
        assertThat(records.statesMovedTo()).containsExactly(STARTING, STOPPED, STARTING);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Worker board-2's link is down, so instance")
                .contains("gets another split, without worker board-2 in any part")
                .doesNotContain("refused to start");
    }

    /**
     * On two boards, board 1's link goes down after its reading, and board 1 refuses the MAIN part. The helper that ran
     * is stopped, and the record passes through STOPPING. Board 1 is left out of every part, so no split fits, and the
     * lease fails (D429).
     */
    @Test
    void aMainPartRefusedForALinkDownOnTwoBoardsStopsItsHelperAndFailsTheLease(
            final CapturedOutput output
    ) {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.takeLinkDownSinceTheReading(BOARD_1);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_2);
        assertThat(records.statesMovedTo()).containsExactly(STARTING, STOPPING, STOPPED);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Worker board-1's link is down, so instance")
                .contains("failed: no new instance of it fits the workers left")
                .doesNotContain("refused to start");
    }

    /**
     * Suppose a board's reading for the plan said its link was up, but its fresh reading at the split's start says
     * down. The board takes no part. The lease goes to a split without it before anything is recorded or started
     * (D411, D429).
     */
    @Test
    void aSplitsStartLeavesOutABoardWhoseFreshReadingSaysItsLinkIsDown(
            final CapturedOutput output
    ) {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        addWorker(BOARD_3, "board-3", gib(14));
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        workers.reportFreeMemory(BOARD_3, free(10));
        server.reconcile();
        workers.takeLinkDown(BOARD_2);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_3, HELPER));
        assertThat(records.statesMovedTo()).containsExactly(STARTING);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("worker board-2's link is down, so it takes no part in a split")
                .doesNotContain("so instance");
    }

    /**
     * While the only other board's link is down, a model that only a split could hold stays offered. Its lease is
     * refused with a reason that names that board, so DEALER keeps the request waiting. Once a reading says the link is
     * up again, DECK logs it, and the next lease runs on both boards (D429).
     */
    @Test
    void aSplitOnlyModelStaysOfferedAndItsLeaseIsRefusedNamingTheBoardWhoseLinkIsDown(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        workers.takeLinkDown(BOARD_2);
        server.reconcile();

        assertThat(server.modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .contains(HUGE);
        assertThatThrownBy(() -> server.acquireLease(HUGE, SESSION_A))
                .isInstanceOf(LeaseConflictException.class)
                .hasMessage("No worker has room for %s. %s".formatted(
                        HUGE,
                        "A split can't use a worker whose link is down: board-2"
                ));

        workers.bringLinkUp(BOARD_2);
        server.reconcile();

        final var lease = server.acquireLease(HUGE, SESSION_B).lease();
        awaitReady(lease.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_2, HELPER));
        assertThat(output.getOut())
                .contains("Worker board-2's link is up again, so DECK may give it parts of splits");
    }

    /**
     * With the only other board's link down since its reading, no split fits without that board, so the lease fails.
     * DECK keeps the board's answer as its link's state until the next reading, so the next lease is refused at once,
     * naming the board. Once a reading says the link is up, the next lease runs on both boards: the board wasn't
     * refused the profile (D429).
     */
    @Test
    void aBoardWhoseLinkWentDownHelpsTheNextSplitOnceItsLinkIsUp(final CapturedOutput output) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.takeLinkDownSinceTheReading(BOARD_2);

        final var failed = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(failed.id(), EVICTED);
        awaitNoLiveInstances();
        assertThat(workers.stopRequestWorkers()).isEmpty();
        assertThatThrownBy(() -> server.acquireLease(HUGE, SESSION_C))
                .isInstanceOf(LeaseConflictException.class)
                .hasMessageEndingWith("A split can't use a worker whose link is down: board-2");
        workers.bringLinkUp(BOARD_2);
        server.reconcile();
        final var helped = server.acquireLease(HUGE, SESSION_B).lease();
        awaitReady(helped.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_2, HELPER));
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Worker board-2's link is down, so instance")
                .contains("failed: no new instance of it fits the workers left")
                .doesNotContain("refused to start");
    }

    /**
     * An idle split whose helper's board reads its link as down takes no new lease, and isn't stopped: it may survive a
     * short drop. Its model isn't LOADED meanwhile. Once a reading says the link is up, the next lease gets the same
     * split, with nothing started (D429).
     */
    @Test
    void anIdleSplitTakesNoNewLeaseWhileItsLinkIsDown() {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        final var first = server.acquireLease(HUGE, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());
        final var splitId = modelInstanceRepository.liveModelInstances().getFirst().id();
        final var startsBefore = workers.startRequests().size();
        workers.takeLinkDown(BOARD_2);
        server.reconcile();

        assertThatThrownBy(() -> server.acquireLease(HUGE, SESSION_B))
                .isInstanceOf(LeaseConflictException.class)
                .hasMessageEndingWith("A split can't use a worker whose link is down: board-2");
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::id)
                .containsExactly(splitId);
        assertThat(workers.stopRequestWorkers()).isEmpty();
        assertThat(readinessOf(HUGE)).isEqualTo(UNLOADED);

        workers.bringLinkUp(BOARD_2);
        server.reconcile();
        final var next = server.acquireLease(HUGE, SESSION_C).lease();
        awaitReady(next.id());
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::id)
                .containsExactly(splitId);
        assertThat(workers.startRequests()).hasSize(startsBefore);
        assertThat(readinessOf(HUGE)).isEqualTo(LOADED);
    }

    /** How DECK offers {@code profileId} now: LOADED while an instance of it runs that takes a new lease. */
    private Readiness readinessOf(final ModelProfileId profileId) {
        return server.modelProfiles().profiles().stream()
                .filter(profile -> profile.id().equals(profileId))
                .findFirst()
                .orElseThrow()
                .readiness();
    }

    /**
     * A board whose reading says its link is down gets no part of a split, so it refuses none, and DECK logs why
     * (D429).
     */
    @Test
    void aBoardWhoseReadingSaysItsLinkIsDownGetsNoPartOfASplit(final CapturedOutput output) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        addWorker(BOARD_3, "board-3", gib(14));
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        workers.reportFreeMemory(BOARD_3, free(10));
        workers.takeLinkDown(BOARD_2);
        server.reconcile();

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_1, MAIN), tuple(BOARD_3, HELPER));
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Worker board-2's link is down, so DECK gives it no part of a split "
                        + "until a reading says it's up")
                .doesNotContain("so instance");
    }

    /** A MAIN start refused for want of the files after its lease ended starts nothing else: no lease is left. */
    @Test
    void aMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse(
            final CapturedOutput output
    ) {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.evictLease(lease.id());

        heldAfterPlan.letStartGoOn();

        awaitNoLiveInstances();
        awaitLogged(
                output,
                "Worker board-1 doesn't hold the files of qwen3-8b, so instance %s of %s couldn't start there"
                        .formatted(instanceId, SMALL),
                "Instance %s of %s ended with its lease".formatted(instanceId, SMALL)
        );
        assertThat(workers.startRequests()).isEmpty();
    }

    /**
     * A split's MAIN start refused for want of the files after the split's lease ended ends the split, helper included,
     * and starts nothing else.
     */
    @Test
    void aSplitsMainStartRefusedForFilesGoneAfterItsLeaseEndedStartsNothingElse(
            final CapturedOutput output
    ) {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        final var lease = server.acquireLease(HUGE, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.evictLease(lease.id());

        heldAfterPlan.letStartGoOn();

        awaitNoLiveInstances();
        awaitLogged(
                output,
                "Worker board-1 doesn't hold the files of qwen4-35b-a3b, so instance %s of %s couldn't start there"
                        .formatted(instanceId, HUGE),
                "Instance %s of %s ended with its lease".formatted(instanceId, HUGE)
        );
        assertThat(workers.startRequests())
                .extracting(InferenceServerStartRequest::role)
                .containsExactly(HELPER);
        assertThat(workers.stopped()).hasSize(1);
    }

    /**
     * A board that refuses a MAIN start for want of the files launched nothing, so it isn't asked to stop the instance.
     * The instance ends at once, its record going from STARTING to STOPPED, and the lease moves, though the board
     * wouldn't answer a stop.
     */
    @Test
    void aBoardThatRefusedAStartForFilesGoneIsntAskedToStopIt() {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.refuseStops(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(boardsRunningInstances(SMALL)).containsExactly(BOARD_2);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::state)
                .containsExactly(RUNNING);
        assertThat(workers.stopRequestWorkers()).doesNotContain(BOARD_1);
        assertThat(records.statesMovedTo()).containsExactly(STARTING, STOPPED, STARTING);
    }

    /**
     * A split whose MAIN board refuses the start for want of the files, and wouldn't answer a stop, isn't asked to stop
     * it. Only the helper is stopped, so the memory is free, and on two boards the lease runs with the roles swapped.
     * The split's record is STOPPING while its helper stops, since the helper ran.
     */
    @Test
    void aSplitRunsWithTheRolesSwappedThoughTheBoardThatRefusedItsMainPartWontStop() {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.refuseStops(BOARD_1);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER));
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_2);
        assertThat(records.statesMovedTo()).containsExactly(STARTING, STOPPING, STOPPED, STARTING);
    }

    /**
     * While a split whose MAIN start was refused for want of the files stops its helper, its memory stays taken in
     * DECK's view, so another lease can't take it in that moment. The view frees it and reserves the lease's next split
     * in one step, under its lock.
     */
    @Test
    void anotherLeaseCantTakeASplitsMemoryWhileItsHelperStops() {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        final var refusalDuringTheStop = new AtomicReference<RuntimeException>();
        workers.onNextStop(BOARD_2, () -> {
            try {
                server.acquireLease(LARGE, SESSION_B);
            } catch (LeaseConflictException refusal) {
                refusalDuringTheStop.set(refusal);
            }
        });

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(refusalDuringTheStop.get()).isInstanceOf(LeaseConflictException.class);
        assertThat(partsOfTheRunningInstance())
                .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER));
    }

    /**
     * A split whose MAIN start is refused for want of the files, and whose helper's board then refuses the stop, is
     * left stopping, for reconciliation. It keeps its memory until its workers let it go, so on two boards its lease
     * fails: no other split has room.
     */
    @Test
    void aSplitWhoseHelperStopIsRefusedAfterItsMainStartIsRefusedForFilesKeepsItsMemory(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.refuseStops(BOARD_2);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitLogged(
                output,
                "Worker board-2 couldn't stop instance",
                "failed: no new instance of it fits the workers left"
        );
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        assertThat(stateOf(instanceId)).isEqualTo(STOPPING);

        workers.allowStops(BOARD_2);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return stateOf(instanceId) == STOPPED;
        });
    }

    /**
     * A split whose MAIN start is refused for want of the files, and whose helper's stop then fails in a way DECK
     * doesn't expect, doesn't leave its lease loading: the instance is left to reconciliation, and the lease fails.
     */
    @Test
    void aStopThatFailsUnexpectedlyAfterAMainStartRefusedForFilesGoneDoesntLeaveTheLeaseLoading(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();
        workers.loseModelFilesSinceTheReport(BOARD_1);
        workers.failStopsUnexpectedly(BOARD_2);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitLogged(output, "couldn't be stopped; reconciliation will ask again");
    }

    /**
     * A board that refused a profile's main start takes it again once its program reports a changed configuration
     * (D426). That happens after an operator raises a model's limit and restarts the worker. DECK doesn't have to
     * restart. While the refusal lasts, the profile is hidden, since the only other board is disabled.
     */
    @Test
    void aBoardThatRefusedAStartTakesItAgainOnceItsConfigurationChanges(
            final CapturedOutput output
    ) {
        workers.reportConfigurationRevision(BOARD_1, new ConfigurationRevision("3f9c2a7b1d04"));
        disable(BOARD_2);
        workers.refuseStarts(BOARD_1);
        final var refusedLease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitState(refusedLease.id(), EVICTED);
        awaitThreadsEnded();
        server.reconcile();
        assertThatThrownBy(() -> server.acquireLease(SMALL, SESSION_B))
                .isInstanceOf(UnknownProfileException.class);

        workers.allowStarts(BOARD_1);
        workers.reportConfigurationRevision(BOARD_1, new ConfigurationRevision("a1b2c3d4e5f6"));
        server.reconcile();

        final var nextLease = server.acquireLease(SMALL, SESSION_B).lease();
        awaitReady(nextLease.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_1);
        assertThat(output.getOut()).contains(
                "Worker board-1 reports a changed configuration, revision a1b2c3d4e5f6 after 3f9c2a7b1d04, so its "
                        + "refusals end: DECK may give it boards/qwen3-8b's main parts again"
        );
    }

    /**
     * A board that refuses a start, as for a model its configuration doesn't name, launched nothing, so it isn't asked
     * to stop the instance: the instance ends at once, its record going from STARTING to STOPPED, though the board
     * wouldn't answer a stop.
     */
    @Test
    void aBoardThatRefusedAStartIsntAskedToStopIt() {
        final var records = new RecordedStateChanges();
        modelInstanceRepository = records;
        server = newServer();
        server.reconcile();
        disable(BOARD_2);
        workers.refuseStarts(BOARD_1);
        workers.refuseStops(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
        assertThat(workers.stopRequestWorkers()).isEmpty();
        assertThat(records.statesMovedTo()).containsExactly(STARTING, STOPPED);
    }

    /**
     * A split whose MAIN worker's files went missing since DECK last read its report is planned again in its turn,
     * before anything starts (D419), without that worker in its MAIN part only: it still helps, since a helper gets its
     * share over the link (D421). So on two boards the same lease runs with the roles swapped, and no worker is
     * refused.
     */
    @Test
    void aSplitWhoseMainWorkersFilesWentMissingRunsWithThatWorkerHelping(
            final CapturedOutput output
    ) {
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        server.reconcile();
        workers.loseModelFiles(BOARD_1);

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.parts())
                        .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                        .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER)));
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("worker board-1 no longer holds the files of qwen4-35b-a3b")
                .doesNotContain("refused to start");
    }

    @Test
    void anInstanceThatDoesntLoadInTimeFailsItsLease() {
        workers.pollsToLoad = Integer.MAX_VALUE;

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
    }

    /** A model that failed to load keeps its memory until the board has let it go: the next one waits for it (#402). */
    @Test
    void aFailedStartKeepsItsMemoryUntilTheBoardHasLetItGo() {
        disable(BOARD_2);
        workers.pollsToStop = 50;
        workers.failNextLoad(BOARD_1);
        final var failed = server.acquireLease(LARGE, SESSION_A).lease();
        awaitState(failed.id(), EVICTED);

        assertThatThrownBy(() -> server.acquireLease(OTHER_LARGE, SESSION_B))
                .isInstanceOf(LeaseConflictException.class);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::state)
                .containsExactly(STOPPING);

        awaitNoLiveInstances();
        awaitReady(server.acquireLease(OTHER_LARGE, SESSION_B).lease().id());
    }

    @Test
    void aWorkerThatLosesAnInstanceWhileItLoadsFailsItsLease() {
        workers.pollsToLoad = Integer.MAX_VALUE;
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !workers.runningOn(BOARD_1).isEmpty());

        workers.crashes(BOARD_1, workers.runningOn(BOARD_1).iterator().next());

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
    }

    /** No worker was asked to start an instance whose start couldn't be recorded: it's forgotten (#403). */
    @Test
    void aStartThatCantBeRecordedFailsItsLeaseAndForgetsItsPlan() {
        modelInstanceRepository = new FailingFirstMove(PLANNED, STARTING);
        server = newServer();
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances()).isEmpty();
        assertThat(workers.startRequests()).isEmpty();
    }

    /** A failed start whose stop can't be recorded is settled by reconciliation once the board has let it go (#403). */
    @Test
    void aFailedStartWhoseStopCantBeRecordedIsSettledByReconciliation(final CapturedOutput output) {
        modelInstanceRepository = new FailingFirstMove(STARTING, STOPPING);
        server = newServer();
        server.reconcile();
        workers.failNextLoad(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.liveModelInstances().isEmpty();
        });
        assertThat(output.getOut())
                .contains("stop couldn't be recorded; reconciliation will settle it");
    }

    @Test
    void aLeaseEndingWhileItsInstanceLoadsLeavesTheInstanceForTheNextLease() {
        workers.pollsToLoad = 30;
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        server.evictLease(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(server.lease(first.id()).state()).isEqualTo(EVICTED);
    }

    /** An instance whose lease ended before it ran runs on, idle, and serves the next lease at once. */
    @Test
    void anInstanceWhoseLeaseEndedBeforeItRanRunsOnIdle() {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.evictLease(first.id());

        heldAfterPlan.letStartGoOn();

        await().atMost(WAIT).until(() -> stateOf(instanceId) == RUNNING);
        assertThat(server.acquireLease(SMALL, SESSION_B).lease().state()).isEqualTo(READY);
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(server.lease(first.id()).state()).isEqualTo(EVICTED);
    }

    /** A start that fails after its lease ended has no lease to fail; its instance is stopped all the same. */
    @Test
    void aStartThatFailsAfterItsLeaseEndedIsStoppedWithNoLeaseToFail(final CapturedOutput output) {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        workers.failNextLoad(BOARD_1);
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.evictLease(lease.id());

        heldAfterPlan.letStartGoOn();

        awaitNoLiveInstances();
        assertThat(workers.stopped()).hasSize(1);
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Instance %s of %s on worker board-1 failed to start"
                        .formatted(instanceId, SMALL))
                .doesNotContain("failed with its instance");
    }

    /**
     * A failed instance its worker doesn't let go within the stop timeout stays stopping, and reconciliation asks again
     * until it has gone.
     */
    @Test
    void aFailedInstanceNotLetGoInTimeIsLeftToReconciliation(final CapturedOutput output) {
        workers.failNextLoad(BOARD_1);
        workers.ignoreStops(BOARD_1);
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitState(lease.id(), EVICTED);
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();

        awaitLogged(
                output,
                "Instance %s on worker board-1 didn't stop within %s; reconciliation will ask again"
                        .formatted(instanceId, STOP_TIMEOUT)
        );
        assertThat(stateOf(instanceId)).isEqualTo(STOPPING);

        workers.obeyStops(BOARD_1);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return stateOf(instanceId) == STOPPED;
        });
    }

    /** A failed start whose record didn't move to STOPPING may still run on its worker: it's stopped all the same. */
    @Test
    void aFailedStartWhoseRecordDidntMoveToStoppingIsStoppedAllTheSame(final CapturedOutput output) {
        final var records = new UnchangingRecords();
        records.refuseMovesTo(STOPPING);
        modelInstanceRepository = records;
        server = newServer();
        server.reconcile();
        workers.failNextLoad(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitLogged(output, "its record isn't STOPPING");
        assertThat(workers.stopped()).hasSize(1);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.liveModelInstances().isEmpty();
        });
    }

    /** A lease that takes a new instance before its record exists is logged with the instance's id, which DECK chose. */
    @Test
    void aLeaseOnANewInstanceNotYetRecordedIsLoggedWithItsId(final CapturedOutput output) {
        final var heldPlan = new HeldPlan();
        modelInstanceRepository = heldPlan;
        server = newServer();
        server.reconcile();
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        server.releaseLease(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();
        heldPlan.letPlanBeRecorded();

        awaitReady(second.id());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        assertThat(output.getOut()).contains(
                "Lease %s on %s uses instance %s, PLANNED".formatted(second.id(), SMALL, instanceId)
        );
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** Reconciliation while a new instance's plan is recorded, but before its worker is asked, leaves the plan alone (#420). */
    @Test
    void reconciliationLeavesTheRecordedPlanOfAStartUnderWayAlone() {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());

        server.reconcile();
        heldAfterPlan.letStartGoOn();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.state()).isEqualTo(RUNNING));
    }

    /** Reconciliation leaves an instance its worker runs to the start under way, which records it running itself. */
    @Test
    void reconciliationLeavesAnInstanceItsWorkerRunsToItsStartUnderWay() {
        final var heldRunning = new HeldRunning();
        modelInstanceRepository = heldRunning;
        server = newServer();
        server.reconcile();
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(heldRunning::holdsRunning);

        server.reconcile();

        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.state()).isEqualTo(STARTING));
        heldRunning.letRunningBeRecorded();
        awaitReady(lease.id());
    }

    /** A start whose plan can't be recorded fails its lease, and asks no worker to stop what none was asked to start. */
    @Test
    void aStartWhosePlanCantBeRecordedFailsItsLeaseAndStopsNothing(final CapturedOutput output) {
        final var failingPlan = new FailingPlan();
        modelInstanceRepository = failingPlan;
        server = newServer();
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.startRequests()).isEmpty();
        awaitThreadsEnded();
        assertThat(output.getOut())
                .contains("Instance %s of %s on worker board-1 failed to start"
                        .formatted(failingPlan.unrecordedPlanId(), SMALL))
                .doesNotContain("has stopped");
    }

    /** A split whose plan can't be recorded fails its lease. No worker failed, and the log names the instance. */
    @Test
    void aSplitWhosePlanCantBeRecordedFailsItsLeaseNamingItsInstance(final CapturedOutput output) {
        final var failingPlan = new FailingPlan();
        modelInstanceRepository = failingPlan;
        server = newServer();
        offerProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);
        workers.reportFreeMemory(BOARD_1, free(14));
        workers.reportFreeMemory(BOARD_2, free(12));
        server.reconcile();

        final var lease = server.acquireLease(HUGE, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.startRequests()).isEmpty();
        assertThat(output.getOut()).contains(
                "Instance %s of %s failed to start: simulated database failure"
                        .formatted(failingPlan.unrecordedPlanId(), HUGE)
        );
    }

    /** Reconciliation that can't reach a worker during a start's plan adds no second copy of the new instance (#420). */
    @Test
    void reconciliationAddsNoSecondCopyOfAnInstanceWhoseStartIsUnderWay() {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());
        workers.makeUnreachable(BOARD_1);
        server.reconcile();
        workers.makeReachable(BOARD_1);
        heldAfterPlan.letStartGoOn();
        awaitReady(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(workers.startRequests()).hasSize(2);
        assertThat(modelInstanceRepository.liveModelInstances()).hasSize(2);
    }

    /** A start whose record isn't PLANNED any more fails its lease, and asks no worker to start it (#411). */
    @Test
    void aStartWhoseRecordIsntPlannedAnyMoreFailsItsLeaseAndStartsNothing() {
        final var records = new UnchangingRecords();
        records.refuseMovesTo(STARTING);
        modelInstanceRepository = records;
        server = newServer();
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.startRequests()).isEmpty();
        assertThat(modelInstanceRepository.liveModelInstances()).isEmpty();
    }

    /** An instance whose record isn't STARTING any more when it runs fails its lease, and is stopped (#411). */
    @Test
    void anInstanceWhoseRecordIsntStartingAnyMoreWhenItRunsFailsItsLeaseAndIsStopped() {
        final var records = new UnchangingRecords();
        records.refuseRunning();
        modelInstanceRepository = records;
        server = newServer();
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        awaitNoLiveInstances();
        assertThat(workers.stopped()).hasSize(1);
    }

    /** An idle instance whose end can't be recorded once it has stopped still makes room, and the log says so (#411). */
    @Test
    void anIdleInstanceWhoseEndCantBeRecordedStillMakesRoom(final CapturedOutput output) {
        final var records = new UnchangingRecords();
        modelInstanceRepository = records;
        server = newServer();
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());
        records.refuseMovesTo(STOPPED);

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        awaitReady(second.id());
        assertThat(output.getOut()).contains("end wasn't recorded: its record isn't STOPPING");
    }

    /** An idle instance whose end can't be written once it has stopped still makes room; reconciliation records its end. */
    @Test
    void anIdleInstanceWhoseEndCantBeWrittenStillMakesRoom(final CapturedOutput output) {
        modelInstanceRepository = new FailingFirstMove(STOPPING, STOPPED);
        server = newServer();
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        final var idleId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.releaseLease(first.id());

        awaitReady(server.acquireLease(OTHER_LARGE, SESSION_B).lease().id());

        assertThat(output.getOut())
                .contains("Instance " + idleId + "'s end couldn't be recorded; reconciliation will");
        assertThat(stateOf(idleId)).isEqualTo(STOPPING);
        server.reconcile();
        assertThat(stateOf(idleId)).isEqualTo(STOPPED);
    }

    /** Reconciliation that can't record a PLANNED instance's start leaves it to the next one, and says so (#411). */
    @Test
    void reconciliationThatCantRecordAStartSaysSo(final CapturedOutput output) {
        final var records = new UnchangingRecords();
        modelInstanceRepository = records;
        server = newServer();
        final var instanceId = planInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.STARTING);
        records.refuseMovesTo(STARTING);

        server.reconcile();

        assertThat(output.getOut()).contains("Instance " + instanceId + "'s start wasn't recorded");
        assertThat(stateOf(instanceId)).isEqualTo(PLANNED);
    }

    /** Reconciliation that can't record that an instance runs leaves it to the next one, and says so (#411). */
    @Test
    void reconciliationThatCantRecordAnInstanceRunningSaysSo(final CapturedOutput output) {
        final var records = new UnchangingRecords();
        modelInstanceRepository = records;
        server = newServer();
        final var instanceId = planInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);
        records.refuseRunning();

        server.reconcile();

        assertThat(output.getOut()).contains(
                "Instance " + instanceId + " runs on worker board-1, but its record changed"
        );
        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
    }

    /** Reconciliation that can't record an instance's end leaves it to the next one, and says so (#411). */
    @Test
    void reconciliationThatCantRecordAnEndSaysSo(final CapturedOutput output) {
        final var records = new UnchangingRecords();
        modelInstanceRepository = records;
        server = newServer();
        final var instanceId = recordInstance(STARTING);
        records.refuseMovesTo(STOPPED);

        server.reconcile();

        assertThat(output.getOut()).contains("Instance " + instanceId + "'s end wasn't recorded");
        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
    }

    /** A start that doesn't reach its worker is asked again: a start is safe to repeat. */
    @Test
    void aStartThatDoesntReachItsWorkerIsAskedAgain() {
        workers.beUnreachableAtNextStart(BOARD_1);

        awaitReady(server.acquireLease(SMALL, SESSION_A).lease().id());

        assertThat(workers.startRequests()).hasSize(1);
    }

    /**
     * A start the worker refuses, as one whose configuration lacks the model does, isn't asked again: its lease fails, an
     * operator is told why, and from then on the profile goes to the other board, while other profiles still go to this
     * one (#410).
     */
    @Test
    void aStartTheWorkerRefusesIsntAskedAgainAndKeepsItsProfileOffThatBoard(final CapturedOutput output) {
        workers.refuseStarts(BOARD_1);
        final var refused = server.acquireLease(SMALL, SESSION_A).lease();
        awaitState(refused.id(), EVICTED);
        awaitNoLiveInstances();
        workers.allowStarts(BOARD_1);

        final var small = server.acquireLease(SMALL, SESSION_B).lease();
        final var large = server.acquireLease(LARGE, SESSION_C).lease();

        assertThat(workers.refusedStartInstanceIds()).hasSize(1);
        assertThat(output.getOut()).contains(
                "ERROR",
                ("Worker board-1 refused to start qwen3-8b for instance %s of %s: "
                        + "the worker has no model qwen3-8b (simulated). "
                        + "Until the worker reports a changed configuration or DECK restarts, "
                        + "DECK gives %s's main parts only to its other workers")
                        .formatted(workers.refusedStartInstanceIds().getFirst(), SMALL, SMALL)
        );
        awaitReady(small.id());
        awaitReady(large.id());
        assertThat(boardsRunning(SMALL)).containsExactly(BOARD_2);
        assertThat(boardsRunning(LARGE)).containsExactly(BOARD_1);
    }

    /** A profile that every board able to hold it has refused to start is hidden (#410). */
    @Test
    void aProfileEveryBoardRefusedIsHidden() {
        workers.refuseStarts(BOARD_1);
        workers.refuseStarts(BOARD_2);
        awaitState(server.acquireLease(SMALL, SESSION_A).lease().id(), EVICTED);
        awaitNoLiveInstances();
        awaitState(server.acquireLease(SMALL, SESSION_B).lease().id(), EVICTED);
        awaitNoLiveInstances();

        assertThatThrownBy(() -> server.acquireLease(SMALL, SESSION_C))
                .isInstanceOf(UnknownProfileException.class);
        assertThat(server.modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .doesNotContain(SMALL)
                .contains(LARGE);
    }

    /** A worker that refuses DECK's key fails the start without being asked again, and an operator is told to check it (#410). */
    @Test
    void aWorkerThatRefusesDecksKeyFailsTheStartWithoutBeingAskedAgain(final CapturedOutput output) {
        workers.refuseKeyAtStarts(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.refusedStartInstanceIds()).hasSize(1);
        assertThat(output.getOut()).contains(
                "ERROR",
                ("Worker board-1 refused DECK's key, so instance %s of %s couldn't start: "
                        + "check DECK's key file /etc/deck/board-1.key for this worker against the worker's key")
                        .formatted(workers.refusedStartInstanceIds().getFirst(), SMALL)
        );
    }

    /** A start the worker made, but whose answer was lost, is asked again; a start is safe to repeat, so one server runs. */
    @Test
    void aStartWhoseAnswerIsLostIsAskedAgain() {
        workers.loseNextStartAnswer(BOARD_1);

        awaitReady(server.acquireLease(SMALL, SESSION_A).lease().id());

        assertThat(workers.startRequests()).hasSize(2);
        assertThat(workers.runningOn(BOARD_1)).hasSize(1);
    }

    @Test
    void aWorkerThatDoesntAnswerForAWhileWhileItsInstanceLoadsIsAskedAgain() {
        workers.pollsToLoad = 2;
        workers.silenceFor(BOARD_1, 3);
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
    }

    @Test
    void aWorkerThatStopsAnInstanceWhileItLoadsFailsItsLease() {
        workers.pollsToLoad = Integer.MAX_VALUE;
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !workers.runningOn(BOARD_1).isEmpty());

        workers.stopsByItself(BOARD_1, workers.runningOn(BOARD_1).iterator().next());

        awaitState(lease.id(), EVICTED);
    }

    /**
     * A worker that goes silent while its instance loads fails the lease. The instance, recorded stopping, keeps its
     * memory until the worker is back and has let it go (#402).
     */
    @Test
    void aWorkerThatGoesSilentWhileItsInstanceLoadsFailsItsLeaseAndItsInstanceIsStoppedOnceItsBack() {
        workers.pollsToLoad = Integer.MAX_VALUE;
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !workers.runningOn(BOARD_1).isEmpty());
        workers.makeUnreachable(BOARD_1);

        awaitState(lease.id(), EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::state)
                .containsExactly(STOPPING);
        assertThat(workers.runningOn(BOARD_1)).hasSize(1);

        workers.makeReachable(BOARD_1);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.liveModelInstances().isEmpty();
        });
        assertThat(workers.runningOn(BOARD_1)).isEmpty();
    }

    /** The next attempt, as DEALER makes one, waits: the idle instance that won't stop keeps its memory (#401). */
    @Test
    void anIdleInstanceThatWontStopFailsTheLeaseThatNeededItsRoomAndKeepsItsMemory(
            final CapturedOutput output
    ) {
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        final var idleId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.releaseLease(first.id());
        workers.ignoreStops(BOARD_1);

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        awaitState(second.id(), EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::state)
                .containsExactly(STOPPING);
        assertThatThrownBy(() -> server.acquireLease(OTHER_LARGE, SESSION_B))
                .isInstanceOf(LeaseConflictException.class);
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(output.getOut())
                .contains("Instance " + idleId + " didn't stop: worker board-1 didn't let it go");
    }

    /** A make-room that fails never reaches its second victim; reconciliation puts it back in line, and it serves again (#404). */
    @Test
    void aVictimThatAFailedMakeRoomNeverReachedServesAgainAfterReconciliation() {
        disable(BOARD_2);
        final var unusedLongest = recordRunning(Instant.parse("2026-12-01T00:00:00Z"));
        final var usedLater = recordRunning(Instant.parse("2026-12-02T00:00:00Z"));
        workers.ignoreStopsOf(unusedLongest);
        server.reconcile();

        // 14 GiB with two idle 6 GiB instances: 10 GiB more needs both stopped, and the first won't stop
        final var lease = server.acquireLease(LARGE, SESSION_A).lease();
        awaitState(lease.id(), EVICTED);
        server.reconcile();

        assertThat(server.acquireLease(SMALL, SESSION_B).lease().state()).isEqualTo(READY);
        assertThat(workers.stopped()).doesNotContain(usedLater);
        assertThat(workers.startRequests()).isEmpty();
    }

    @Test
    void aWorkerSilentForAWhileDuringAStopIsAskedAgain() {
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        final var idleId = modelInstanceRepository.liveModelInstances().getFirst().id();
        server.releaseLease(first.id());
        workers.silenceFor(BOARD_1, 2);

        awaitReady(server.acquireLease(OTHER_LARGE, SESSION_B).lease().id());

        assertThat(stateOf(idleId)).isEqualTo(STOPPED);
    }

    /** Disabling a board ends its leases and stops its instances; the next lease goes elsewhere (#407). */
    @Test
    void aDisabledBoardsInstancesEndTheirLeasesAndAreStopped() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();

        disable(BOARD_1);

        assertThat(server.lease(lease.id()).state()).isEqualTo(EVICTED);
        assertThat(offered(SMALL).readiness()).isEqualTo(UNLOADED);
        assertThat(workers.stopped()).containsExactly(instanceId);
        assertThat(stateOf(instanceId)).isEqualTo(STOPPING);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return stateOf(instanceId) == STOPPED;
        });
        awaitReady(server.acquireLease(SMALL, SESSION_B).lease().id());
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(instance -> instance.parts().getFirst().workerId())
                .containsExactly(BOARD_2);
    }

    /** A disabled board's idle instance, with no lease to end, is stopped. */
    @Test
    void aDisabledBoardsIdleInstanceIsStopped(final CapturedOutput output) {
        final var idleId = recordRunning(Instant.parse("2026-12-01T00:00:00Z"));
        server.reconcile();

        disable(BOARD_1);

        assertThat(workers.stopped()).containsExactly(idleId);
        assertThat(stateOf(idleId)).isEqualTo(STOPPING);
        awaitThreadsEnded();
        assertThat(output.getOut()).doesNotContain("its instance's worker is disabled");
    }

    /** A plan an earlier run left on a board that's now disabled is forgotten: no worker was asked to start it. */
    @Test
    void aPlanLeftOnADisabledBoardIsForgottenWithNoStop(final CapturedOutput output) {
        final var leftPlan = planInstance();
        workers.makeUnreachable(BOARD_1);

        disable(BOARD_1);

        assertThat(modelInstanceRepository.modelInstance(leftPlan)).isEmpty();
        awaitThreadsEnded();
        assertThat(output.getOut()).doesNotContain("couldn't stop inference server");
    }

    @Test
    void anEvictedLeaseRecordsItsInstancesLastUse() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());

        server.evictLease(lease.id());

        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.lastUsedAt()).isNotNull());
    }

    /** An exception nothing handles, which ends a start's thread after its instance runs, is logged as an error. */
    @Test
    void anUnexpectedErrorThatEndsAStartsThreadIsLogged(final CapturedOutput output) {
        disable(BOARD_2);
        // the start's own reading, then the one after its instance runs, which breaks
        workers.breakStatusAfter(BOARD_1, 1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        awaitLogged(
                output,
                "Thread start-" + lease.id() + " ended with an unexpected error",
                "a bug in reading the status (simulated)"
        );
    }

    /** Evicting a lease whose instance failed, and let it go, records no instance's use. */
    @Test
    void anEvictedLeaseWithNoInstanceRecordsNoUse() {
        workers.refuseStarts(BOARD_1);
        workers.refuseStarts(BOARD_2);
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitState(lease.id(), EVICTED);

        assertThat(server.evictLease(lease.id()).state()).isEqualTo(EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances()).isEmpty();
    }

    @Test
    void anIdleInstanceFoundStartingIsStoppedToMakeRoomToo() {
        disable(BOARD_2);
        final var starting = recordInstance(STARTING);
        workers.runs(BOARD_1, starting, InstanceState.STARTING);
        final var otherStarting = recordInstance(STARTING);
        workers.runs(BOARD_1, otherStarting, InstanceState.STARTING);
        server.reconcile();

        awaitReady(server.acquireLease(LARGE, SESSION_A).lease().id());

        assertThat(workers.stopped()).containsExactlyInAnyOrder(starting, otherStarting);
    }

    @Test
    void reconciliationStopsAgainAnInstanceRecordedStoppingThatStillRuns() {
        final var instanceId = recordInstance(STARTING);
        modelInstanceRepository.changeModelInstanceState(instanceId, STARTING, STOPPING, now());
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);

        server.reconcile();

        assertThat(workers.stopped()).containsExactly(instanceId);
    }

    @Test
    void reconciliationRecordsAPlannedInstanceThatAWorkerRunsAsStartedOrRunning() {
        final var startingOne = planInstance();
        final var runningOne = planInstance();
        workers.runs(BOARD_1, startingOne, InstanceState.STARTING);
        workers.runs(BOARD_1, runningOne, InstanceState.RUNNING);

        server.reconcile();

        assertThat(stateOf(startingOne)).isEqualTo(STARTING);
        assertThat(stateOf(runningOne)).isEqualTo(RUNNING);
    }

    @Test
    void reconciliationLeavesAStoppingInferenceServerAlone() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.STOPPING);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
        assertThat(workers.stopped()).isEmpty();
    }

    /** A start under way records its instance, and the worker runs it, between reconciliation's read and its question (#403). */
    @Test
    void reconciliationKeepsAnInferenceServerRecordedSinceItReadTheRecords() {
        final List<ModelInstanceId> recordedMeanwhile = new CopyOnWriteArrayList<>();
        workers.onNextList(BOARD_1, () -> {
            final var instanceId = recordInstance(STARTING);
            workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);
            recordedMeanwhile.add(instanceId);
        });

        server.reconcile();

        assertThat(recordedMeanwhile).hasSize(1);
        assertThat(workers.stopped()).isEmpty();
    }

    /** A worker that can't take a stop keeps its servers, and is asked again at the next reconciliation (#403). */
    @Test
    void aStopTheWorkerCantTakeIsAskedForAgainAtTheNextReconciliation(final CapturedOutput output) {
        final var unknown = new ModelInstanceId(
                UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d98")
        );
        workers.runs(BOARD_1, unknown, FAILED);
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, FAILED);
        workers.refuseStops(BOARD_1);

        server.reconcile();

        assertThat(workers.runningOn(BOARD_1)).contains(unknown, instanceId);
        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
        assertThat(output.getOut())
                .contains(
                        "couldn't stop inference server " + unknown + "; the next reconciliation will ask again"
                );

        workers.allowStops(BOARD_1);
        server.reconcile();

        assertThat(workers.stopped()).containsExactlyInAnyOrder(unknown, instanceId);
    }

    @Test
    void reconciliationStopsAnInferenceServerDeckDoesntKnow() {
        final var unknown = new ModelInstanceId(
                UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d99")
        );
        workers.runs(BOARD_1, unknown, InstanceState.RUNNING);

        server.reconcile();

        assertThat(workers.stopped()).containsExactly(unknown);
    }

    @Test
    void reconciliationFindsAStartingInstanceRunning() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow())
                .extracting(ModelInstance::state, instance -> instance.address() != null)
                .containsExactly(RUNNING, true);
        assertThat(offered(SMALL).readiness()).isEqualTo(LOADED);
    }

    @Test
    void reconciliationRecordsAnInstanceWhoseServerHasGoneAsStopped() {
        final var instanceId = recordInstance(STARTING);
        modelInstanceRepository.markModelInstanceRunning(
                instanceId,
                new InferenceServerAddress("192.0.2.11:20000")
        );

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
    }

    @Test
    void reconciliationForgetsAnInstanceThatWasPlannedButNeverStarted() {
        final var instanceId = planInstance();

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId)).isEmpty();
    }

    /**
     * A plan an earlier run left, which a worker silent at reconciliation kept, serves no lease: a lease on its profile
     * gets an instance that starts, rather than waiting for one nobody started (#412).
     */
    @Test
    void aPlanLeftByAnEarlierRunServesNoLease() {
        final var leftPlan = planInstance();
        workers.makeUnreachable(BOARD_1);
        server.reconcile();
        workers.makeReachable(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(workers.startRequests()).hasSize(1);
        assertThat(stateOf(leftPlan)).isEqualTo(PLANNED);
    }

    @Test
    void reconciliationRecordsAFailedInferenceServerAsStoppedAndClearsIt() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, FAILED);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
        assertThat(workers.stopped()).containsExactly(instanceId);
    }

    /**
     * An inference server reported outside worker.yaml, running with no address, fails only its own settling: the
     * worker's other records, the other workers and the refresh still go on (#409).
     */
    @Test
    void oneBadAnswerLeavesTheRestOfAReconciliationToGoOn(final CapturedOutput output) {
        final var badlyReported = recordInstance(STARTING);
        workers.runsWithoutAddress(BOARD_1, badlyReported);
        final var gone = recordInstance(STARTING);
        final var unknown = newInstanceId();
        workers.runs(BOARD_2, unknown, InstanceState.RUNNING);

        server.reconcile();

        assertThat(output.getOut()).contains(
                "Inference server " + badlyReported + " on worker board-1 couldn't be settled"
        );
        assertThat(stateOf(badlyReported)).isEqualTo(STARTING);
        assertThat(stateOf(gone)).isEqualTo(STOPPED);
        assertThat(workers.stopped()).containsExactly(unknown);
    }

    /** The end of a gone instance that can't be recorded is left for the next reconciliation, which records it (#409). */
    @Test
    void aGoneInstanceWhoseEndCantBeRecordedIsRecordedNextTime(final CapturedOutput output) {
        modelInstanceRepository = new FailingFirstMove(STARTING, STOPPED);
        server = newServer();
        final var instanceId = recordInstance(STARTING);

        server.reconcile();

        assertThat(output.getOut()).contains(
                "Instance " + instanceId + "'s end couldn't be recorded; the next reconciliation tries again"
        );
        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
        server.reconcile();
        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
    }

    /** A worker that stops answering is logged once, with the reason, and once when it answers again: not at every run (#409). */
    @Test
    void aWorkerThatStopsAnsweringIsLoggedOnceEachWay(final CapturedOutput output) {
        workers.makeUnreachable(BOARD_1);
        server.reconcile();
        server.reconcile();
        workers.makeReachable(BOARD_1);
        server.reconcile();
        server.reconcile();

        final var stoppedAnswering = "Worker board-1 doesn't answer, so its records stay as they are until it does: "
                + "Worker board-1 is unavailable: unreachable (simulated)";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(stoppedAnswering), -1)).hasSize(2);
        assertThat(output.getOut().split(Pattern.quote("Worker board-1 answers again"), -1)).hasSize(2);
    }

    /**
     * A worker the deployment authorizes no engine on is never used: reconciliation warns of it once, not at every run
     * (#414).
     */
    @Test
    void aWorkerThatRunsNoEngineIsWarnedOfOnce(final CapturedOutput output) {
        workerRepository.add(new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f3")),
                new WorkerName("board-3"),
                URI.create("http://192.0.2.13:8083"),
                Path.of("/etc/deck/board-3.key"),
                gib(14),
                ACTIVE,
                Map.of()
        ));

        server.reconcile();
        server.reconcile();

        final var warning = "The deployment authorizes no engine on worker board-3, so DECK places no instance on it";
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
        assertThat(output.getOut()).doesNotContain("authorizes no engine on worker board-1");
    }

    @Test
    void reconciliationLeavesAnUnreachableWorkersRecordsAsTheyAre() {
        final var instanceId = recordInstance(STARTING);
        workers.makeUnreachable(BOARD_1);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
    }

    @Test
    void reconciliationFailsTheLeaseOfAnInstanceThatHasGone() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        workers.crashes(BOARD_1, instanceId);

        server.reconcile();

        assertThat(server.lease(lease.id()).state()).isEqualTo(EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances()).isEmpty();
    }

    @Test
    void afterARestartARunningInstanceIsFoundAgainAndServesALeaseAtOnce() {
        awaitReady(server.acquireLease(SMALL, SESSION_A).lease().id());

        server = newServer();
        server.reconcile();
        final var lease = server.acquireLease(SMALL, SESSION_B).lease();

        assertThat(lease.state()).isEqualTo(READY);
        assertThat(workers.startRequests()).hasSize(1);
    }

    @Test
    void aLeaseOnAnInstanceFoundStartingIsReadyOnceItRuns() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.STARTING);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        assertThat(lease.state()).isEqualTo(LOADING);
        awaitReady(lease.id());
        assertThat(workers.startRequests()).isEmpty();
    }

    /**
     * A lease that waits for an instance found starting is ready, and its instance keeps running, when reconciliation
     * records the instance running before the wait does (#443).
     */
    @Test
    void aLeaseWaitingForAStartIsReadyWhenReconciliationRecordsItRunningFirst() throws InterruptedException {
        final var heldAfterRunning = new HeldAfterRunning();
        final var reconciliation = reconciliationHeldAfterRecordingRunning(heldAfterRunning);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        heldAfterRunning.letWriterGoOn();
        assertThat(reconciliation.join(WAIT)).isTrue();
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.state()).isEqualTo(RUNNING));
        assertThat(workers.stopped()).isEmpty();
    }

    /** A lease that waits for a start fails when the record says its instance runs at another address (#443). */
    @Test
    void aLeaseWaitingForAStartFailsWhenTheRecordSaysItRunsElsewhere() throws InterruptedException {
        final var heldAfterRunning = new HeldAfterRunning();
        heldAfterRunning.recordElsewhere();
        final var reconciliation = reconciliationHeldAfterRecordingRunning(heldAfterRunning);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        heldAfterRunning.letWriterGoOn();
        assertThat(reconciliation.join(WAIT)).isTrue();
    }

    /**
     * Reconciliation counts a split instance running only once its MAIN part runs: a HELPER running means it has started,
     * and the helper's address isn't where the instance answers.
     */
    @Test
    void reconciliationRecordsASplitInstanceRunningOnlyOnceItsMainPartRuns() {
        final var instanceId = recordSplitInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.STARTING, MAIN);
        workers.runs(BOARD_2, instanceId, InstanceState.RUNNING, HELPER);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING, MAIN);
        server.reconcile();
        assertThat(modelInstanceRepository.modelInstance(instanceId)).hasValueSatisfying(record -> {
            assertThat(record.state()).isEqualTo(RUNNING);
            assertThat(record.address()).isEqualTo(workers.addressOf(BOARD_1, instanceId));
        });
    }

    /** A split instance whose helper has gone from its worker ends as a whole (D416): its MAIN part is stopped. */
    @Test
    void aSplitInstanceThatLosesAPartEndsAsAWhole() {
        final var instanceId = recordRunningSplitInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING, MAIN);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1);
    }

    /** A split instance whose helper failed ends as a whole too: every part is stopped, MAIN first (D402). */
    @Test
    void aSplitInstanceWhosePartFailedHasEveryPartStoppedMainFirst() {
        final var instanceId = recordRunningSplitInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING, MAIN);
        workers.runs(BOARD_2, instanceId, FAILED, HELPER);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1, BOARD_2);
    }

    /**
     * A split instance with its helper on a board that's disabled is stopped on every board at once, MAIN first, in the
     * reconciliation that finds the board disabled, not only the MAIN part with the helper left to the next one.
     */
    @Test
    void aSplitInstanceWithAPartOnADisabledBoardIsStoppedOnEveryBoardAtOnce() {
        final var instanceId = recordRunningSplitInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING, MAIN);
        workers.runs(BOARD_2, instanceId, InstanceState.RUNNING, HELPER);
        server.reconcile();
        workerRepository.disable(BOARD_2);

        server.reconcile();

        assertThat(stateOf(instanceId)).isEqualTo(STOPPING);
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1, BOARD_2);
    }

    /**
     * An idle split instance stopped to make room on one board is stopped on every board, MAIN first: 11 GiB on board 1 and
     * 9 on board 2 leave neither 14 GiB board room for a 6 GiB instance until it goes.
     */
    @Test
    void anIdleSplitInstanceStoppedToMakeRoomIsStoppedOnEveryBoard() {
        final var instanceId = recordRunningSplitInstance();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING, MAIN);
        workers.runs(BOARD_2, instanceId, InstanceState.RUNNING, HELPER);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitReady(lease.id());
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1, BOARD_2);
        assertThat(stateOf(instanceId)).isEqualTo(STOPPED);
    }

    @Test
    void onlyProfilesWithTheirNeedsAreOfferedHere() {
        assertThat(server.modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .containsExactlyInAnyOrder(SMALL, LARGE, OTHER_LARGE);
        assertThat(offered(SMALL).readiness()).isEqualTo(UNLOADED);
        assertThat(server.state().profiles()).hasSize(3);
        assertThatThrownBy(() -> server.acquireLease(EXTERNAL, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);
    }

    @Test
    void aProfilesLoadingTimeIsOfferedInMilliseconds() {
        final var profileId = new ModelProfileId("boards/qwen3-14b");
        workers.configureModel(new WorkerModelName("qwen3-14b"));
        profileRepository.offer(new ModelProfile(
                profileId,
                new ModelName("Qwen3"),
                32768,
                Duration.ofSeconds(45),
                null,
                new ModelName("qwen3-14b"),
                new TokenPrices(0, 0, 0),
                new LocalProfileNeeds(LLAMA_CPP, gib(6))
        ));
        server.reconcile();

        assertThat(offered(profileId).loadingTimeMs()).isEqualTo(45_000);
        assertThat(offered(SMALL).loadingTimeMs()).isNull();
    }

    /** A LOCAL profile whose deployment left out its engine and memory is hidden, and the log says why, once. */
    @Test
    void aProfileWithoutItsNeedsIsHiddenWithOneWarning(final CapturedOutput output) {
        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(EXTERNAL, SESSION_A))
                .isInstanceOf(UnknownProfileException.class);

        final var warning = "Profile " + EXTERNAL + " isn't offered: it doesn't say which engine it needs and how much memory";
        assertThat(output.getOut()).contains("WARN").contains(warning);
        awaitThreadsEnded();
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
    }

    /** A chat on a ready lease goes to its instance's inference server, with the key file for its engine. */
    @Test
    void aChatGoesToItsInstancesInferenceServerWithItsEnginesKey() throws IOException {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());

        assertThat(chat(lease.id())).isEqualTo(FakeInferenceServerChats.ANSWER);
        assertThat(inferenceServerChats.chatTargets()).singleElement()
                .satisfies(chatTarget -> {
                    assertThat(chatTarget.workerName()).isEqualTo(new WorkerName("board-1"));
                    assertThat(chatTarget.address()).hasToString("192.0.2.11:20000");
                    assertThat(chatTarget.keyFile())
                            .isEqualTo(Path.of("/etc/deck/board-1-inference.key"));
                    assertThat(chatTarget.profileId()).isEqualTo(SMALL);
                });
    }

    /** A chat on a lease still loading waits for its instance to run, then goes to it, as the stub's does. */
    @Test
    void aChatOnALeaseStillLoadingWaitsForItsInstanceToRun() throws IOException {
        workers.pollsToLoad = 5;
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        assertThat(chat(lease.id())).isEqualTo(FakeInferenceServerChats.ANSWER);
        assertThat(server.lease(lease.id()).state()).isEqualTo(READY);
    }

    @Test
    void aChatOnALeaseThatHasEndedIsRefused() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());
        server.releaseLease(lease.id());

        assertThatThrownBy(() -> chat(lease.id())).isInstanceOf(LeaseInactiveException.class);
        assertThat(inferenceServerChats.chatTargets()).isEmpty();
    }

    /**
     * A chat whose instance doesn't run within the load timeout is refused, with when to ask again: DECK's own wait ran
     * out, rather than the inference server refusing it. The start is held meanwhile.
     */
    @Test
    void aChatWhoseInstanceDoesntRunInTimeIsRefusedUntilLater() {
        final var heldAfterPlan = new HeldAfterPlan();
        modelInstanceRepository = heldAfterPlan;
        server = newServer();
        server.reconcile();
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        try {
            assertThatThrownBy(() -> chat(lease.id()))
                    .isInstanceOf(LeaseNotReadyException.class)
                    .hasMessageStartingWith("Lease " + lease.id() + "'s instance didn't run")
                    .satisfies(notReady -> assertThat(((LeaseNotReadyException) notReady).retryAfter())
                            .isEqualTo(READINESS_INTERVAL));
        } finally {
            heldAfterPlan.letStartGoOn();
        }
    }

    private String chat(final LeaseId leaseId) throws IOException {
        final var answer = new ByteArrayOutputStream();
        server.openChatStream(leaseId, null, ChatRequest.parse("{\"messages\": []}", JSON))
                .writeTo(answer);
        return answer.toString(UTF_8);
    }

    private OfferedProfile offered(final ModelProfileId profileId) {
        return server.modelProfiles().profiles().stream()
                .filter(profile -> profile.id().equals(profileId))
                .findFirst()
                .orElseThrow();
    }

    private static FreeMemoryBytes free(final int gibibytes) {
        return new FreeMemoryBytes((long) gibibytes << 30);
    }

    /** The boards that the live instances of {@code profileId} run on. */
    private List<WorkerId> boardsRunning(final ModelProfileId profileId) {
        return modelInstanceRepository.liveModelInstances().stream()
                .filter(instance -> instance.profileId().equals(profileId))
                .map(instance -> instance.parts().getFirst().workerId())
                .toList();
    }

    /** The workers and roles of the parts of the one instance that runs. */
    private List<Tuple> partsOfTheRunningInstance() {
        return modelInstanceRepository.liveModelInstances().stream()
                .filter(instance -> instance.state() == RUNNING)
                .flatMap(instance -> instance.parts().stream())
                .map(part -> tuple(part.workerId(), part.role()))
                .toList();
    }

    /** The boards whose instances of {@code profileId} run: one left stopping isn't counted. */
    private List<WorkerId> boardsRunningInstances(final ModelProfileId profileId) {
        return modelInstanceRepository.liveModelInstances().stream()
                .filter(instance -> instance.profileId().equals(profileId))
                .filter(instance -> instance.state() == RUNNING)
                .map(instance -> instance.parts().getFirst().workerId())
                .toList();
    }

    private ModelInstanceState stateOf(final ModelInstanceId instanceId) {
        return modelInstanceRepository.modelInstance(instanceId).orElseThrow().state();
    }

    private void awaitReady(final LeaseId leaseId) {
        awaitState(leaseId, READY);
    }

    private void awaitState(final LeaseId leaseId, final LeaseState state) {
        await().atMost(WAIT).until(() -> server.lease(leaseId).state() == state);
    }

    /**
     * Waits until the captured output holds every one of {@code lines}. A lease's start thread writes some lines after
     * the change of state that a test waits for. An instance's end, for one, is logged after its record ends (#517). So
     * a test can't read those lines at once.
     */
    private static void awaitLogged(final CapturedOutput output, final String... lines) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(output.getOut()).contains(lines));
    }

    /**
     * Waits until every start thread of this test has ended, before a check that a line is absent or appears only once
     * ({@link TrackedLifecycleThreads}).
     */
    private void awaitThreadsEnded() {
        lifecycleThreads.awaitAllEnded(WAIT);
    }

    /** Waits for every instance's end to be recorded: a failed one's is, once its worker has let it go. */
    private void awaitNoLiveInstances() {
        await().atMost(WAIT).until(() -> modelInstanceRepository.liveModelInstances().isEmpty());
    }

    /** A 6 GiB instance of the small profile on board 1, recorded and running, last used at {@code lastUsedAt}. */
    private ModelInstanceId recordRunning(final Instant lastUsedAt) {
        final var instanceId = recordInstance(STARTING);
        modelInstanceRepository.markModelInstanceRunning(
                instanceId,
                new InferenceServerAddress("192.0.2.11:20000")
        );
        modelInstanceRepository.markModelInstanceUsed(instanceId, lastUsedAt);
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);
        return instanceId;
    }

    /** A repository whose first move from {@code from} to {@code to} fails, as it would with the database gone. */
    private static final class FailingFirstMove extends FakeModelInstanceRepository {
        private final ModelInstanceState from;
        private final ModelInstanceState to;
        private final AtomicBoolean failed = new AtomicBoolean();

        private FailingFirstMove(final ModelInstanceState from, final ModelInstanceState to) {
            this.from = from;
            this.to = to;
        }

        @Override
        public boolean changeModelInstanceState(
                final ModelInstanceId instanceId,
                final ModelInstanceState moveFrom,
                final ModelInstanceState moveTo,
                final Instant at
        ) {
            if (moveFrom == from && moveTo == to && failed.compareAndSet(false, true)) {
                throw new IllegalStateException("simulated database failure");
            }
            return super.changeModelInstanceState(instanceId, moveFrom, moveTo, at);
        }
    }

    /** A repository that records a new instance's plan only once the test lets it, so its record doesn't exist until then. */
    private static final class HeldPlan extends FakeModelInstanceRepository {
        private final AtomicBoolean planMayBeRecorded = new AtomicBoolean();

        void letPlanBeRecorded() {
            planMayBeRecorded.set(true);
        }

        @Override
        public ModelInstance plan(
                final ModelInstanceId instanceId,
                final ModelProfileId profileId,
                final List<ModelInstancePart> parts,
                final Instant at
        ) {
            await().atMost(WAIT).untilTrue(planMayBeRecorded);
            return super.plan(instanceId, profileId, parts, at);
        }
    }

    /** A repository that holds a new instance's start once its plan is recorded, until the test lets it go on. */
    private static final class HeldAfterPlan extends FakeModelInstanceRepository {
        private final AtomicBoolean startMayGoOn = new AtomicBoolean();

        void letStartGoOn() {
            startMayGoOn.set(true);
        }

        @Override
        public ModelInstance plan(
                final ModelInstanceId instanceId,
                final ModelProfileId profileId,
                final List<ModelInstancePart> parts,
                final Instant at
        ) {
            final var planned = super.plan(instanceId, profileId, parts, at);
            await().atMost(WAIT).untilTrue(startMayGoOn);
            return planned;
        }
    }

    /** A repository that holds the first record of an instance running until the test lets it go on. */
    private static final class HeldRunning extends FakeModelInstanceRepository {
        private final AtomicBoolean reached = new AtomicBoolean();
        private final AtomicBoolean runningMayBeRecorded = new AtomicBoolean();

        /** Whether the first record of an instance running has reached the repository, which holds it. */
        boolean holdsRunning() {
            return reached.get() && !runningMayBeRecorded.get();
        }

        void letRunningBeRecorded() {
            runningMayBeRecorded.set(true);
        }

        @Override
        public boolean markModelInstanceRunning(
                final ModelInstanceId instanceId,
                final InferenceServerAddress address
        ) {
            if (reached.compareAndSet(false, true)) {
                await().atMost(WAIT).untilTrue(runningMayBeRecorded);
            }
            return super.markModelInstanceRunning(instanceId, address);
        }
    }

    /**
     * Instance records that hold the writer of the first record of an instance running right after it's written, as
     * reconciliation is held before it refreshes the server's view. That record can be given another address.
     */
    private static final class HeldAfterRunning extends FakeModelInstanceRepository {
        private static final InferenceServerAddress ANOTHER_ADDRESS = InferenceServerAddress.of(
                new IpAddress("192.0.2.99"),
                8099
        );

        private final AtomicBoolean reached = new AtomicBoolean();
        private final AtomicBoolean writerMayGoOn = new AtomicBoolean();
        private volatile boolean recordingElsewhere;

        /** Whether the first record of an instance running has been written, and its writer is held. */
        boolean holdsWriter() {
            return reached.get() && !writerMayGoOn.get();
        }

        void letWriterGoOn() {
            writerMayGoOn.set(true);
        }

        /** Makes the first record of an instance running give another address than the worker's. */
        void recordElsewhere() {
            recordingElsewhere = true;
        }

        @Override
        public boolean markModelInstanceRunning(
                final ModelInstanceId instanceId,
                final InferenceServerAddress address
        ) {
            if (!reached.compareAndSet(false, true)) {
                return super.markModelInstanceRunning(instanceId, address);
            }
            final var marked = super.markModelInstanceRunning(
                    instanceId,
                    recordingElsewhere ? ANOTHER_ADDRESS : address
            );
            await().atMost(WAIT).untilTrue(writerMayGoOn);
            return marked;
        }
    }

    /**
     * Instance records that remember the state that each change of state moved a record to, in order. A move to
     * RUNNING isn't one: it's recorded with the instance's address.
     */
    private static final class RecordedStateChanges extends FakeModelInstanceRepository {
        private final List<ModelInstanceState> statesMovedTo = new CopyOnWriteArrayList<>();

        List<ModelInstanceState> statesMovedTo() {
            return List.copyOf(statesMovedTo);
        }

        @Override
        public boolean changeModelInstanceState(
                final ModelInstanceId instanceId,
                final ModelInstanceState from,
                final ModelInstanceState to,
                final Instant at
        ) {
            final var changed = super.changeModelInstanceState(instanceId, from, to, at);
            if (changed) {
                statesMovedTo.add(to);
            }
            return changed;
        }
    }

    /** Instance records whose chosen changes don't happen and return false, as when something else changed them first. */
    private static final class UnchangingRecords extends FakeModelInstanceRepository {
        private final Set<ModelInstanceState> refusedMoveTargets = ConcurrentHashMap.newKeySet();
        private volatile boolean refusingRunning;

        void refuseMovesTo(final ModelInstanceState to) {
            refusedMoveTargets.add(to);
        }

        void refuseRunning() {
            refusingRunning = true;
        }

        @Override
        public boolean changeModelInstanceState(
                final ModelInstanceId instanceId,
                final ModelInstanceState from,
                final ModelInstanceState to,
                final Instant at
        ) {
            return !refusedMoveTargets.contains(to)
                    && super.changeModelInstanceState(instanceId, from, to, at);
        }

        @Override
        public boolean markModelInstanceRunning(
                final ModelInstanceId instanceId,
                final InferenceServerAddress address
        ) {
            return !refusingRunning && super.markModelInstanceRunning(instanceId, address);
        }
    }

    /** A repository that can't record a plan, as with the database gone. It keeps the id of the plan it refused. */
    private static final class FailingPlan extends FakeModelInstanceRepository {
        private final AtomicReference<ModelInstanceId> unrecordedPlanId = new AtomicReference<>();

        ModelInstanceId unrecordedPlanId() {
            return requireNonNull(unrecordedPlanId.get(), "a plan was refused");
        }

        @Override
        public ModelInstance plan(
                final ModelInstanceId instanceId,
                final ModelProfileId profileId,
                final List<ModelInstancePart> parts,
                final Instant at
        ) {
            unrecordedPlanId.set(instanceId);
            throw new IllegalStateException("simulated database failure");
        }
    }

    private static ModelInstanceId newInstanceId() {
        return new ModelInstanceId(randomUUID());
    }

    private static ModelInstancePart onBoard1() {
        return new ModelInstancePart(BOARD_1, MAIN, gib(6), Share.WHOLE);
    }

    /** A new instance of the small profile on board 1, recorded as PLANNED. */
    private ModelInstanceId planInstance() {
        return modelInstanceRepository.plan(
                newInstanceId(),
                SMALL,
                List.of(onBoard1()),
                now()
        ).id();
    }

    /** A split instance of the huge profile, its MAIN part on board 1 and a HELPER on board 2, recorded as in {@code state}. */
    private ModelInstanceId recordSplitInstance(final ModelInstanceState state) {
        final var instanceId = modelInstanceRepository.plan(
                newInstanceId(),
                HUGE,
                List.of(
                        new ModelInstancePart(BOARD_1, MAIN, gib(11), new Share(0.55)),
                        new ModelInstancePart(BOARD_2, HELPER, gib(9), new Share(0.45))
                ),
                now()
        ).id();
        modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, state, now());
        return instanceId;
    }

    /** A split instance recorded running, as {@link #recordSplitInstance} plans it, answering at its MAIN part's address. */
    private ModelInstanceId recordRunningSplitInstance() {
        final var instanceId = recordSplitInstance(STARTING);
        modelInstanceRepository.markModelInstanceRunning(
                instanceId,
                InferenceServerAddress.of(new IpAddress("192.0.2.11"), 20100)
        );
        return instanceId;
    }

    /** An instance of the small profile on board 1, recorded as in {@code state}, starting or later. */
    private ModelInstanceId recordInstance(final ModelInstanceState state) {
        final var instanceId = planInstance();
        modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, state, now());
        return instanceId;
    }

    /**
     * Restarts the server with an instance its worker is still starting, which reconciliation finds; then the worker runs
     * it, and a second reconciliation starts on a thread of its own, which {@code heldAfterRunning} holds right after it
     * records the instance running, before it refreshes the server's view. Returns that reconciliation's thread.
     */
    private Thread reconciliationHeldAfterRecordingRunning(final HeldAfterRunning heldAfterRunning) {
        modelInstanceRepository = heldAfterRunning;
        server = newServer();
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.STARTING);
        server.reconcile();
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);
        final var reconciliation = Thread.ofVirtual().start(server::reconcile);
        await().atMost(WAIT).until(heldAfterRunning::holdsWriter);
        return reconciliation;
    }

    /** Offers a profile; a LOCAL one's model is in every worker's configuration, with its files there (D403, D419). */
    private void offerProfile(
            final ModelProfileId profileId,
            final String upstreamModelName,
            final @Nullable Long memoryBytes
    ) {
        if (memoryBytes != null && WorkerModelName.isWorkerModelName(upstreamModelName)) {
            workers.configureModel(new WorkerModelName(upstreamModelName));
        }
        profileRepository.offer(new ModelProfile(
                profileId,
                new ModelName("Qwen3"),
                32768,
                null,
                null,
                new ModelName(upstreamModelName),
                new TokenPrices(0, 0, 0),
                mapNullable(
                        memoryBytes,
                        memory -> new LocalProfileNeeds(LLAMA_CPP, new MemoryBytes(memory))
                )
        ));
    }

    private void addWorker(
            final WorkerId workerId,
            final String name,
            final LifecycleState state
    ) {
        addWorker(workerId, name, gib(14), state);
    }

    /** An active board of {@code memory} in all, authorized for llama.cpp. */
    private void addWorker(final WorkerId workerId, final String name, final MemoryBytes memory) {
        addWorker(workerId, name, memory, ACTIVE);
    }

    private void addWorker(
            final WorkerId workerId,
            final String name,
            final MemoryBytes memory,
            final LifecycleState state
    ) {
        workerRepository.add(new Worker(
                workerId,
                new WorkerName(name),
                URI.create("http://192.0.2.11:8083"),
                Path.of("/etc/deck/" + name + ".key"),
                memory,
                state,
                Map.of(LLAMA_CPP, Path.of("/etc/deck/" + name + "-inference.key"))
        ));
    }

    private void disable(final WorkerId workerId) {
        workerRepository.disable(workerId);
        server.reconcile();
    }
}
