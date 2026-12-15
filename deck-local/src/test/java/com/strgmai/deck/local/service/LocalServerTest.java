package com.strgmai.deck.local.service;

import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.PROFILE_PRICE;
import static com.strgmai.deck.jooq.Tables.WORKER;
import static com.strgmai.deck.jooq.Tables.WORKER_ENGINE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.time.Instant.now;
import static java.time.ZoneOffset.UTC;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.repository.ModelInstanceRepository;
import com.strgmai.deck.repository.ModelProfileRepository;
import com.strgmai.deck.repository.TestDatabase;
import com.strgmai.deck.repository.WorkerRepository;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/**
 * The LOCAL server, over its real repositories on PostgreSQL and simulated workers' programs: where a lease's instance
 * goes, how it starts, fails and ends, and how reconciliation brings DECK's records in line with the boards.
 */
@ExtendWith(OutputCaptureExtension.class)
class LocalServerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** Longer than {@link #QUICK}: a lease ready within QUICK never waited a whole readiness interval of this length. */
    private static final Duration LONG_READINESS_INTERVAL = Duration.ofSeconds(5);
    private static final Duration QUICK = Duration.ofSeconds(1);
    private static final long GIB = 1L << 30;
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    private static final UUID DEFINITION_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
    /** 6 GiB: two fit on one board. */
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    /** 10 GiB: one per board. */
    private static final ModelProfileId LARGE = new ModelProfileId("boards/qwen3.8-27b");
    private static final ModelProfileId OTHER_LARGE = new ModelProfileId("boards/qwen3-30b");
    private static final ModelProfileId EXTERNAL = new ModelProfileId("nebius/qwen3-30b");
    /** 20 GiB: more than a board has, until #171 splits a model across boards. */
    private static final ModelProfileId HUGE = new ModelProfileId("boards/qwen4-35b-a3b");
    private static final SessionRef SESSION_A = new SessionRef("agent-a/s-1");
    private static final SessionRef SESSION_B = new SessionRef("agent-b/s-1");
    private static final SessionRef SESSION_C = new SessionRef("agent-c/s-1");

    private final FakeWorkerPrograms workers = new FakeWorkerPrograms();
    private final ModelInstanceRepository modelInstanceRepository = new ModelInstanceRepository(TestDatabase.dslContext());
    private LocalServer server = newServer();

    private LocalServer newServer() {
        return newServer(modelInstanceRepository);
    }

    private LocalServer newServer(final ModelInstanceRepository instanceRepository) {
        return newServer(instanceRepository, Duration.ofMillis(10));
    }

    private LocalServer newServer(
            final ModelInstanceRepository instanceRepository,
            final Duration readinessInterval
    ) {
        final var dslContext = TestDatabase.dslContext();
        return new LocalServer(
                new DeckProperties(new ServerName("boards"), "deck-key", 30),
                new LocalProperties(
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1),
                        readinessInterval,
                        Duration.ofSeconds(3),
                        Duration.ofSeconds(3)
                ),
                new ModelProfileRepository(dslContext),
                new WorkerRepository(dslContext),
                instanceRepository,
                workers,
                JSON
        );
    }

    @BeforeEach
    void startWithTwoBoardsAndThreeLocalProfiles() {
        TestDatabase.reset();
        final var dslContext = TestDatabase.dslContext();
        dslContext.insertInto(MODEL_DEFINITION).set(MODEL_DEFINITION.ID, DEFINITION_ID).set(MODEL_DEFINITION.NAME, "Qwen3").execute();
        insertProfile(SMALL, "qwen3-8b", 6 * GIB);
        insertProfile(LARGE, "qwen3.8-27b", 10 * GIB);
        insertProfile(OTHER_LARGE, "qwen3-30b", 10 * GIB);
        insertProfile(EXTERNAL, "Qwen/Qwen3-30B", null);
        insertWorker(BOARD_1, "board-1", "ACTIVE");
        insertWorker(BOARD_2, "board-2", "ACTIVE");
        server.reconcile();
    }

    @Test
    void aLeaseStartsAnInstanceOnTheFirstBoardWithRoomAndIsReadyOnceItRuns() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        assertThat(lease.state()).isEqualTo(LOADING);
        awaitReady(lease.id());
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
                    assertThat(instance.parts()).containsExactly(new ModelInstancePart(BOARD_1, MAIN, 6 * GIB, Share.WHOLE));
                });
        assertThat(offered(SMALL).readiness()).isEqualTo(LOADED);
        assertThat(offered(SMALL).activeLeases()).isEqualTo(1);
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

    @Test
    void aSecondLeaseGoesOnTheNextBoardWhenTheFirstHasNoRoom() {
        awaitReady(server.acquireLease(LARGE, SESSION_A).lease().id());
        awaitReady(server.acquireLease(LARGE, SESSION_B).lease().id());

        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(instance -> instance.parts().getFirst().workerId())
                .containsExactlyInAnyOrder(BOARD_1, BOARD_2);
    }

    /** Each board holds one 10 GiB lease: ending one of them makes room, so only one is named (#405). */
    @Test
    void withNoRoomLeftALeaseIsRefusedNamingTheFewestLeasesInTheWayOnOneBoard() {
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
    }

    /** A profile no single board can hold is hidden until #171 splits models, and the log says why, once (#405). */
    @Test
    void aProfileNoSingleBoardCanHoldIsHiddenWithOneWarning(final CapturedOutput output) {
        insertProfile(HUGE, "qwen4-35b-a3b", 20 * GIB);

        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(HUGE, SESSION_A)).isInstanceOf(UnknownProfileException.class);

        final var warning = "Profile " + HUGE + " isn't offered: it needs " + 20 * GIB + " bytes of memory with LLAMA_CPP";
        assertThat(output.getOut()).contains("WARN").contains(warning);
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
        // until reconciliation has found the workers, none is hidden for its size
        assertThat(newServer().modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .contains(HUGE);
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
        assertThat(modelInstanceRepository.modelInstance(idleId).orElseThrow().state()).isEqualTo(STOPPED);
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
        assertThat(modelInstanceRepository.modelInstance(idleId).orElseThrow().state()).isEqualTo(STOPPED);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::profileId)
                .containsExactly(OTHER_LARGE);
    }

    /** The worker is asked at once whether a started instance runs: one that does needn't wait a readiness interval. */
    @Test
    void anInstanceRunningAtTheFirstQuestionReadiesItsLeaseWithoutWaitingAReadinessInterval() {
        server = newServer(modelInstanceRepository, LONG_READINESS_INTERVAL);
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        await().atMost(QUICK).until(() -> server.lease(lease.id()).state() == READY);
    }

    /** The worker is asked at once whether a stopped instance has gone: one that has needn't wait a readiness interval. */
    @Test
    void anIdleInstanceGoneAtTheFirstQuestionMakesRoomWithoutWaitingAReadinessInterval() {
        server = newServer(modelInstanceRepository, LONG_READINESS_INTERVAL);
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
        workers.pollsToStop = 100;
        workers.failNextLoad(BOARD_1);
        final var failed = server.acquireLease(LARGE, SESSION_A).lease();
        awaitState(failed.id(), EVICTED);

        assertThatThrownBy(() -> server.acquireLease(OTHER_LARGE, SESSION_B)).isInstanceOf(LeaseConflictException.class);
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
        server = newServer(new FailingFirstMove(PLANNED, STARTING));
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances()).isEmpty();
        assertThat(workers.startRequests()).isEmpty();
    }

    /** A failed start whose stop can't be recorded is settled by reconciliation once the board has let it go (#403). */
    @Test
    void aFailedStartWhoseStopCantBeRecordedIsSettledByReconciliation(final CapturedOutput output) {
        server = newServer(new FailingFirstMove(STARTING, STOPPING));
        server.reconcile();
        workers.failNextLoad(BOARD_1);

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.liveModelInstances().isEmpty();
        });
        assertThat(output.getOut()).contains("stop couldn't be recorded; reconciliation will settle it");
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

    /** A lease that takes a new instance before its record exists is logged with the instance's id, which DECK chose. */
    @Test
    void aLeaseOnANewInstanceNotYetRecordedIsLoggedWithItsId(final CapturedOutput output) {
        final var heldPlan = new HeldPlan();
        server = newServer(heldPlan);
        server.reconcile();
        final var first = server.acquireLease(SMALL, SESSION_A).lease();
        server.releaseLease(first.id());

        final var second = server.acquireLease(SMALL, SESSION_B).lease();
        heldPlan.letPlanBeRecorded();

        awaitReady(second.id());
        final var instanceId = modelInstanceRepository.liveModelInstances().getFirst().id();
        assertThat(output.getOut()).contains(
                "Lease " + second.id() + " on " + SMALL
                        + " uses instance " + instanceId + ", PLANNED"
        );
        assertThat(workers.startRequests()).hasSize(1);
    }

    /** Reconciliation while a new instance's plan is recorded, but before its worker is asked, leaves the plan alone (#420). */
    @Test
    void reconciliationLeavesTheRecordedPlanOfAStartUnderWayAlone() {
        final var heldAfterPlan = new HeldAfterPlan();
        server = newServer(heldAfterPlan);
        server.reconcile();
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        await().atMost(WAIT).until(() -> !modelInstanceRepository.liveModelInstances().isEmpty());

        server.reconcile();
        heldAfterPlan.letStartGoOn();

        awaitReady(lease.id());
        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.state()).isEqualTo(RUNNING));
    }

    /** A start whose plan can't be recorded fails its lease, and asks no worker to stop what none was asked to start. */
    @Test
    void aStartWhosePlanCantBeRecordedFailsItsLeaseAndStopsNothing(final CapturedOutput output) {
        server = newServer(new FailingPlan());
        server.reconcile();

        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        awaitState(lease.id(), EVICTED);
        assertThat(workers.startRequests()).isEmpty();
        assertThat(output.getOut()).contains("failed to start").doesNotContain("has stopped");
    }

    /** Reconciliation that can't reach a worker during a start's plan adds no second copy of the new instance (#420). */
    @Test
    void reconciliationAddsNoSecondCopyOfAnInstanceWhoseStartIsUnderWay() {
        final var heldAfterPlan = new HeldAfterPlan();
        server = newServer(heldAfterPlan);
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

    @Test
    void aStartWhoseAnswerIsLostIsAskedAgain() {
        workers.refuseNextStart(BOARD_1);

        awaitReady(server.acquireLease(SMALL, SESSION_A).lease().id());

        assertThat(workers.startRequests()).hasSize(1);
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
    void anIdleInstanceThatWontStopFailsTheLeaseThatNeededItsRoomAndKeepsItsMemory() {
        disable(BOARD_2);
        final var first = server.acquireLease(LARGE, SESSION_A).lease();
        awaitReady(first.id());
        server.releaseLease(first.id());
        workers.ignoreStops(BOARD_1);

        final var second = server.acquireLease(OTHER_LARGE, SESSION_B).lease();

        awaitState(second.id(), EVICTED);
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(ModelInstance::state)
                .containsExactly(STOPPING);
        assertThatThrownBy(() -> server.acquireLease(OTHER_LARGE, SESSION_B)).isInstanceOf(LeaseConflictException.class);
        assertThat(workers.startRequests()).hasSize(1);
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

        assertThat(modelInstanceRepository.modelInstance(idleId).orElseThrow().state()).isEqualTo(STOPPED);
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
        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STOPPING);
        await().atMost(WAIT).until(() -> {
            server.reconcile();
            return modelInstanceRepository.modelInstance(instanceId).orElseThrow().state() == STOPPED;
        });
        awaitReady(server.acquireLease(SMALL, SESSION_B).lease().id());
        assertThat(modelInstanceRepository.liveModelInstances())
                .extracting(instance -> instance.parts().getFirst().workerId())
                .containsExactly(BOARD_2);
    }

    @Test
    void anEvictedLeaseRecordsItsInstancesLastUse() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();
        awaitReady(lease.id());

        server.evictLease(lease.id());

        assertThat(modelInstanceRepository.liveModelInstances()).singleElement()
                .satisfies(instance -> assertThat(instance.lastUsedAt()).isNotNull());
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

        assertThat(modelInstanceRepository.modelInstance(startingOne).orElseThrow().state()).isEqualTo(STARTING);
        assertThat(modelInstanceRepository.modelInstance(runningOne).orElseThrow().state()).isEqualTo(RUNNING);
    }

    @Test
    void reconciliationLeavesAStoppingInferenceServerAlone() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.STOPPING);

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STARTING);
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
        final var unknown = new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d98"));
        workers.runs(BOARD_1, unknown, InstanceState.FAILED);
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.FAILED);
        workers.refuseStops(BOARD_1);

        server.reconcile();

        assertThat(workers.runningOn(BOARD_1)).contains(unknown, instanceId);
        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STOPPED);
        assertThat(output.getOut()).contains("couldn't stop inference server " + unknown + "; the next reconciliation will ask again");

        workers.allowStops(BOARD_1);
        server.reconcile();

        assertThat(workers.stopped()).containsExactlyInAnyOrder(unknown, instanceId);
    }

    @Test
    void reconciliationStopsAnInferenceServerDeckDoesntKnow() {
        final var unknown = new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d99"));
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
        modelInstanceRepository.markModelInstanceRunning(instanceId, new InferenceServerAddress("192.0.2.11:20000"));

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STOPPED);
    }

    @Test
    void reconciliationForgetsAnInstanceThatWasPlannedButNeverStarted() {
        final var instanceId = planInstance();

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId)).isEmpty();
    }

    @Test
    void reconciliationRecordsAFailedInferenceServerAsStoppedAndClearsIt() {
        final var instanceId = recordInstance(STARTING);
        workers.runs(BOARD_1, instanceId, InstanceState.FAILED);

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STOPPED);
        assertThat(workers.stopped()).containsExactly(instanceId);
    }

    @Test
    void reconciliationLeavesAnUnreachableWorkersRecordsAsTheyAre() {
        final var instanceId = recordInstance(STARTING);
        workers.makeUnreachable(BOARD_1);

        server.reconcile();

        assertThat(modelInstanceRepository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(STARTING);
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

    @Test
    void onlyProfilesWithTheirNeedsAreOfferedHere() {
        assertThat(server.modelProfiles().profiles())
                .extracting(OfferedProfile::id)
                .containsExactlyInAnyOrder(SMALL, LARGE, OTHER_LARGE);
        assertThat(offered(SMALL).readiness()).isEqualTo(UNLOADED);
        assertThat(server.state().profiles()).hasSize(3);
        assertThatThrownBy(() -> server.acquireLease(EXTERNAL, SESSION_A)).isInstanceOf(UnknownProfileException.class);
    }

    /** A LOCAL profile whose deployment left out its engine and memory is hidden, and the log says why, once. */
    @Test
    void aProfileWithoutItsNeedsIsHiddenWithOneWarning(final CapturedOutput output) {
        server.modelProfiles();
        server.state();
        assertThatThrownBy(() -> server.acquireLease(EXTERNAL, SESSION_A)).isInstanceOf(UnknownProfileException.class);

        final var warning = "Profile " + EXTERNAL + " isn't offered: it doesn't say which engine it needs and how much memory";
        assertThat(output.getOut()).contains("WARN").contains(warning);
        assertThat(output.getOut().split(Pattern.quote(warning), -1)).hasSize(2);
    }

    @Test
    void chatsComeWithTheNextPullRequest() {
        final var lease = server.acquireLease(SMALL, SESSION_A).lease();

        assertThatThrownBy(() -> server.openChatStream(lease.id(), null, ChatRequest.parse("{\"messages\": []}", JSON)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private OfferedProfile offered(final ModelProfileId profileId) {
        return server.modelProfiles().profiles().stream()
                .filter(profile -> profile.id().equals(profileId))
                .findFirst()
                .orElseThrow();
    }

    private void awaitReady(final LeaseId leaseId) {
        awaitState(leaseId, READY);
    }

    private void awaitState(final LeaseId leaseId, final LeaseState state) {
        await().atMost(WAIT).until(() -> server.lease(leaseId).state() == state);
    }

    /** Waits for every instance's end to be recorded: a failed one's is, once its worker has let it go. */
    private void awaitNoLiveInstances() {
        await().atMost(WAIT).until(() -> modelInstanceRepository.liveModelInstances().isEmpty());
    }

    /** A 6 GiB instance of the small profile on board 1, recorded and running, last used at {@code lastUsedAt}. */
    private ModelInstanceId recordRunning(final Instant lastUsedAt) {
        final var instanceId = recordInstance(STARTING);
        modelInstanceRepository.markModelInstanceRunning(instanceId, new InferenceServerAddress("192.0.2.11:20000"));
        modelInstanceRepository.markModelInstanceUsed(instanceId, lastUsedAt);
        workers.runs(BOARD_1, instanceId, InstanceState.RUNNING);
        return instanceId;
    }

    /** A repository whose first move from {@code from} to {@code to} fails, as it would with the database gone. */
    private static final class FailingFirstMove extends ModelInstanceRepository {
        private final ModelInstanceState from;
        private final ModelInstanceState to;
        private final AtomicBoolean failed = new AtomicBoolean();

        private FailingFirstMove(final ModelInstanceState from, final ModelInstanceState to) {
            super(TestDatabase.dslContext());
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

    /** A repository that records a new instance's plan only once the test lets it, so the instance has no id until then. */
    private static final class HeldPlan extends ModelInstanceRepository {
        private final AtomicBoolean planMayBeRecorded = new AtomicBoolean();

        private HeldPlan() {
            super(TestDatabase.dslContext());
        }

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
    private static final class HeldAfterPlan extends ModelInstanceRepository {
        private final AtomicBoolean startMayGoOn = new AtomicBoolean();

        private HeldAfterPlan() {
            super(TestDatabase.dslContext());
        }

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

    /** A repository that can't record a plan, as with the database gone. */
    private static final class FailingPlan extends ModelInstanceRepository {
        private FailingPlan() {
            super(TestDatabase.dslContext());
        }

        @Override
        public ModelInstance plan(
                final ModelInstanceId instanceId,
                final ModelProfileId profileId,
                final List<ModelInstancePart> parts,
                final Instant at
        ) {
            throw new IllegalStateException("simulated database failure");
        }
    }

    private static ModelInstanceId newInstanceId() {
        return new ModelInstanceId(randomUUID());
    }

    private static ModelInstancePart onBoard1() {
        return new ModelInstancePart(BOARD_1, MAIN, 6 * GIB, Share.WHOLE);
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

    /** An instance of the small profile on board 1, recorded as in {@code state}, starting or later. */
    private ModelInstanceId recordInstance(final ModelInstanceState state) {
        final var instanceId = planInstance();
        modelInstanceRepository.changeModelInstanceState(instanceId, PLANNED, state, now());
        return instanceId;
    }

    private static void insertProfile(
            final ModelProfileId profileId,
            final String upstreamModelName,
            final @Nullable Long memoryBytes
    ) {
        final var dslContext = TestDatabase.dslContext();
        final var profileUuid = dslContext.insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, profileId.value())
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, DEFINITION_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, 32768)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {"CODING"})
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, upstreamModelName)
                .set(MODEL_PROFILE.ENGINE, memoryBytes == null ? null : "LLAMA_CPP")
                .set(MODEL_PROFILE.MEMORY_BYTES, memoryBytes)
                .returning(MODEL_PROFILE.ID)
                .fetchSingle()
                .getId();
        dslContext.insertInto(PROFILE_PRICE)
                .set(PROFILE_PRICE.MODEL_PROFILE_ID, profileUuid)
                .set(PROFILE_PRICE.VALID_FROM, Instant.parse("2026-01-01T00:00:00Z").atOffset(UTC))
                .set(PROFILE_PRICE.INPUT_PER_MILLION, BigDecimal.ZERO)
                .set(PROFILE_PRICE.CACHED_INPUT_PER_MILLION, BigDecimal.ZERO)
                .set(PROFILE_PRICE.OUTPUT_PER_MILLION, BigDecimal.ZERO)
                .execute();
    }

    private static void insertWorker(
            final WorkerId workerId,
            final String name,
            final String state
    ) {
        final var dslContext = TestDatabase.dslContext();
        dslContext.insertInto(WORKER)
                .set(WORKER.ID, workerId.value())
                .set(WORKER.NAME, name)
                .set(WORKER.ADDRESS, "http://192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/" + name + ".key")
                .set(WORKER.MEMORY_BYTES, 14 * GIB)
                .set(WORKER.STATE, state)
                .execute();
        dslContext.insertInto(WORKER_ENGINE)
                .set(WORKER_ENGINE.WORKER_ID, workerId.value())
                .set(WORKER_ENGINE.ENGINE, "LLAMA_CPP")
                .set(WORKER_ENGINE.KEY_REF, "/etc/deck/" + name + "-inference.key")
                .execute();
    }

    private void disable(final WorkerId workerId) {
        TestDatabase.dslContext().update(WORKER).set(WORKER.STATE, "DISABLED").where(WORKER.ID.eq(workerId.value())).execute();
        server.reconcile();
    }
}
