package com.strgmai.deck.local.service;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.time.Instant.now;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.service.capacity.LiveModelInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnNewSplitInstance;
import com.strgmai.deck.model.LeaseStore;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.FakeModelInstanceRepository;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.types.TokenPrices;
import com.strgmai.worker.api.model.InstanceState;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * The start of an instance split over several workers (D415, D416), through the capacity's grant and the lifecycle
 * directly, so a test can hold or fail each step of it.
 */
class SplitStartTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");
    /** Needs 20 GiB, more than either 16 GiB board has. */
    private static final ModelProfile QWEN4 = new ModelProfile(
            new ModelProfileId("boards/qwen4-35b-a3b"),
            new ModelName("Qwen4"),
            32768,
            null,
            null,
            new ModelName("qwen4-35b-a3b"),
            new TokenPrices(0, 0, 0),
            new LocalProfileNeeds(LLAMA_CPP, gib(20))
    );
    private static final Worker BOARD_1 = board(1);
    private static final Worker BOARD_2 = board(2);

    private final Object lock = new Object();
    private final LeaseStore leaseStore = new LeaseStore(lock);
    private final LocalCapacity capacity = new LocalCapacity(
            lock,
            leaseStore,
            gib(1),
            Duration.ofSeconds(90)
    );
    private final RecordsRefusingStarts records = new RecordsRefusingStarts();
    private final FakeWorkerPrograms workers = new FakeWorkerPrograms();
    private final WorkerReadings readings = new WorkerReadings(capacity, workers);
    private final TrackedLifecycleThreads lifecycleThreads = new TrackedLifecycleThreads();
    private final ModelInstanceLifecycle lifecycle = new ModelInstanceLifecycle(
            capacity,
            new LocalProperties(
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(1),
                    Duration.ofMillis(10),
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(5),
                    Duration.ofMinutes(1),
                    Duration.ofMinutes(10),
                    Duration.ofSeconds(90),
                    DataSize.ofGigabytes(1),
                    Map.of(LLAMA_CPP, "http://{address}/v1")
            ),
            records,
            workers,
            readings,
            lifecycleThreads
    );

    /**
     * Board 2 has more free memory, so a split puts its MAIN part there and a HELPER on board 1. Both hold the models'
     * files.
     */
    /** No start thread outlives its test, so none acts on a later test's workers or prints into its output (#484). */
    @AfterEach
    void awaitTheTestsThreads() {
        lifecycleThreads.awaitAllEnded(Duration.ofSeconds(10));
    }

    @BeforeEach
    void boardsWithRoomForASplitOverBoth() {
        workers.configureModel(new WorkerModelName("qwen4-35b-a3b"));
        workers.configureModel(new WorkerModelName("qwen3-8b"));
        workers.reportFreeMemory(BOARD_1.id(), free(12));
        workers.reportFreeMemory(BOARD_2.id(), free(13));
        capacity.refresh(List.of(BOARD_1, BOARD_2), List.of(), capacity.lastChange(), now());
        readings.read(BOARD_1);
        readings.read(BOARD_2);
    }

    /**
     * The helper starts first, with its share and no context window; once it runs, the MAIN part starts with its own
     * share and the helper's address and share. Once the MAIN part runs, the instance is recorded running with both parts,
     * and its lease is ready.
     */
    @Test
    void aSplitStartsItsHelperFirstThenItsMainPartWithTheHelpersAddress() {
        workers.pollsToLoad = 2;
        final var split = grantSplit();
        final var mainPart = split.instance().parts().getFirst();
        final var helperPart = split.instance().parts().getLast();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, READY);
        final var requests = workers.startRequests();
        assertThat(requests)
                .extracting(InferenceServerStartRequest::role)
                .containsExactly(HELPER, MAIN);
        assertThat(requests.getFirst().share()).isEqualTo(helperPart.share());
        assertThat(requests.getFirst().contextWindow()).isNull();
        final var helperAddress = workers.inferenceServerInstance(BOARD_1, split.instance().id())
                .map(InferenceServer::address)
                .orElseThrow();
        assertThat(requests.getLast().share()).isEqualTo(mainPart.share());
        assertThat(requests.getLast().helpers()).singleElement().satisfies(helper -> {
            assertThat(helper.address()).isEqualTo(helperAddress);
            assertThat(helper.share()).isEqualTo(helperPart.share());
        });
        assertThat(records.modelInstance(split.instance().id())).hasValueSatisfying(record -> {
            assertThat(record.state()).isEqualTo(RUNNING);
            assertThat(record.parts()).hasSize(2);
        });
    }

    /** A helper that fails to load ends the whole split (D416): its lease fails, no MAIN part starts, and it's stopped. */
    @Test
    void aSplitWhoseHelperFailsToLoadEndsAsAWhole() {
        workers.failNextLoad(BOARD_1.id());
        final var split = grantSplit();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        await().atMost(WAIT).until(() -> records.liveModelInstances().isEmpty());
        assertThat(workers.startRequests())
                .extracting(InferenceServerStartRequest::role)
                .containsExactly(HELPER);
        assertThat(workers.stopped()).contains(split.instance().id());
        assertThat(workers.stopRequestWorkers())
                .as("the MAIN part's worker is asked first (D402), though its part never started")
                .containsExactly(BOARD_2.id(), BOARD_1.id());
    }

    /** A MAIN part its worker refuses ends the whole split too: its lease fails, and the running helper is stopped. */
    @Test
    void aSplitWhoseMainPartIsRefusedStopsItsHelper() {
        workers.refuseStarts(BOARD_2.id());
        final var split = grantSplit();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        await().atMost(WAIT).until(() -> records.liveModelInstances().isEmpty());
        assertThat(workers.inferenceServerInstance(BOARD_1, split.instance().id())).isEmpty();
        final var nextGrant = (OnNewSplitInstance) capacity.grant(QWEN4, OTHER_SESSION, now());
        assertThat(nextGrant.instance().parts())
                .as("board 2 takes no MAIN part while the server runs, but still helps (D424)")
                .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                .containsExactly(tuple(BOARD_1.id(), MAIN), tuple(BOARD_2.id(), HELPER));
    }

    /**
     * A worker whose real free memory, read afresh in its turn, falls short is left out before anything is recorded or
     * started, and with only two boards no split is left without it: the lease fails (D411).
     */
    @Test
    void aSplitIsntStartedWhenAWorkersRealFreeMemoryFallsShort() {
        final var split = grantSplit();
        workers.reportFreeMemory(BOARD_1.id(), free(2));

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        assertThat(workers.startRequests()).isEmpty();
        assertThat(records.liveModelInstances()).isEmpty();
    }

    /** A split whose record can't be moved to STARTING, as when something else changed it, ends before any part starts. */
    @Test
    void aSplitWhoseRecordCantBeMovedToStartingEndsBeforeAnyPartStarts() {
        records.refuseStarts();
        final var split = grantSplit();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        assertThat(workers.startRequests()).isEmpty();
    }

    /**
     * A failed split whose helper's worker doesn't let the helper go in time is left stopping, for reconciliation: its
     * end isn't recorded, though its lease has failed.
     */
    @Test
    void aFailedSplitWhosePartDoesntStopInTimeIsLeftStopping() {
        workers.failNextLoad(BOARD_1.id());
        workers.ignoreStops(BOARD_1.id());
        final var split = grantSplit();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        awaitRecordState(split, STOPPING);
        await().atMost(WAIT)
                .alias("its start has finished, so reconciliation may settle it")
                .until(() -> !capacity.idsWithOperationUnderWay().contains(split.instance().id()));
    }

    /** A failed split whose helper's worker can't be asked to stop it is left stopping too. */
    @Test
    void aFailedSplitWhosePartsWorkerRefusesTheStopIsLeftStopping() {
        workers.failNextLoad(BOARD_1.id());
        workers.refuseStops(BOARD_1.id());
        final var split = grantSplit();

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        awaitRecordState(split, STOPPING);
    }

    /**
     * A third board makes another split possible: board 1 falls short at its fresh reading, so the split is planned again
     * without it, over boards 2 and 3, and starts there (D411).
     */
    @Test
    void aSplitWhoseWorkerFallsShortIsPlannedAgainWithoutIt() {
        final var board3 = board(3);
        workers.reportFreeMemory(board3.id(), free(11));
        capacity.refresh(List.of(BOARD_1, BOARD_2, board3), List.of(), capacity.lastChange(), now());
        readings.read(board3);
        final var split = grantSplit();
        assertThat(split.instance().parts())
                .extracting(ModelInstancePart::workerId)
                .containsExactly(BOARD_2.id(), BOARD_1.id());
        workers.reportFreeMemory(BOARD_1.id(), free(2));

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, READY);
        assertThat(records.liveModelInstances()).singleElement().satisfies(record -> {
            assertThat(record.state()).isEqualTo(RUNNING);
            assertThat(record.parts())
                    .extracting(ModelInstancePart::workerId)
                    .containsExactly(BOARD_2.id(), board3.id());
        });
    }

    /**
     * Two boards that each run an idle 6 GiB instance have 8 GiB free, too little for a 20 GiB split even together: the
     * split makes room, stopping both idle instances, then starts, once each board's fresh reading shows the room.
     */
    @Test
    void aSplitThatMustMakeRoomStopsTheIdleInstancesFirst() {
        workers.simulateMemory(BOARD_1.id(), gib(14), gib(6));
        workers.simulateMemory(BOARD_2.id(), gib(14), gib(6));
        final var idleOnBoard1 = idleInstanceOn(BOARD_1);
        final var idleOnBoard2 = idleInstanceOn(BOARD_2);
        capacity.refresh(List.of(BOARD_1, BOARD_2), records.liveModelInstances(), capacity.lastChange(), now());
        readings.read(BOARD_1);
        readings.read(BOARD_2);
        final var split = grantSplit();
        assertThat(split.victims())
                .extracting(LiveModelInstance::id)
                .containsExactly(idleOnBoard1, idleOnBoard2);

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, READY);
        assertThat(records.modelInstance(idleOnBoard1)).hasValueSatisfying(record ->
                assertThat(record.state()).isEqualTo(STOPPED));
        assertThat(records.modelInstance(idleOnBoard2)).hasValueSatisfying(record ->
                assertThat(record.state()).isEqualTo(STOPPED));
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1.id(), BOARD_2.id());
    }

    /**
     * A board whose status fails once its idle instance has stopped falls short at the check after the stops: the split is
     * planned again without it, and with two boards none is left, so the lease fails.
     */
    @Test
    void aSplitWhoseWorkerFallsShortAfterTheStopsIsPlannedAgainWithoutIt() {
        workers.simulateMemory(BOARD_1.id(), gib(14), gib(6));
        workers.simulateMemory(BOARD_2.id(), gib(14), gib(6));
        idleInstanceOn(BOARD_1);
        idleInstanceOn(BOARD_2);
        capacity.refresh(List.of(BOARD_1, BOARD_2), records.liveModelInstances(), capacity.lastChange(), now());
        readings.read(BOARD_1);
        readings.read(BOARD_2);
        final var split = grantSplit();
        workers.failStatusAfter(BOARD_1.id(), 1);

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        awaitLeaseState(split, EVICTED);
        assertThat(workers.stopRequestWorkers()).containsExactly(BOARD_1.id(), BOARD_2.id());
        assertThat(workers.startRequests()).isEmpty();
    }

    /** A split whose lease ended before its worker fell short isn't planned again: nothing starts, and it leaves the view. */
    @Test
    void aSplitWhoseLeaseEndedIsntPlannedAgain() {
        final var split = grantSplit();
        capacity.releaseLease(split.lease().id(), now());
        workers.reportFreeMemory(BOARD_1.id(), free(2));

        lifecycle.startSplitInstanceInBackground(split.lease(), split.instance(), split.victims(), QWEN4);

        await().atMost(WAIT).until(() -> !capacity.idsWithOperationUnderWay().contains(split.instance().id()));
        assertThat(workers.startRequests()).isEmpty();
        assertThat(records.liveModelInstances()).isEmpty();
    }

    /** An idle 6 GiB instance of another profile, recorded running on {@code board}, which runs it. */
    private ModelInstanceId idleInstanceOn(final Worker board) {
        final var instanceId = records.plan(
                new ModelInstanceId(UUID.randomUUID()),
                new ModelProfileId("boards/qwen3-8b"),
                List.of(new ModelInstancePart(board.id(), MAIN, gib(6), Share.WHOLE)),
                now()
        ).id();
        records.changeModelInstanceState(instanceId, PLANNED, STARTING, now());
        workers.runs(board.id(), instanceId, InstanceState.RUNNING);
        records.markModelInstanceRunning(instanceId, workers.addressOf(board.id(), instanceId));
        return instanceId;
    }

    private void awaitRecordState(final OnNewSplitInstance split, final ModelInstanceState state) {
        await().atMost(WAIT).until(() -> records.modelInstance(split.instance().id())
                .map(record -> record.state() == state)
                .orElse(false));
    }

    /** Instance records that can be made to refuse moving a record to STARTING, as when something else changed it first. */
    private static final class RecordsRefusingStarts extends FakeModelInstanceRepository {
        private volatile boolean refusingStarts;

        void refuseStarts() {
            refusingStarts = true;
        }

        @Override
        public boolean changeModelInstanceState(
                final ModelInstanceId instanceId,
                final ModelInstanceState from,
                final ModelInstanceState to,
                final Instant at
        ) {
            return !(refusingStarts && to == STARTING) && super.changeModelInstanceState(instanceId, from, to, at);
        }
    }

    private OnNewSplitInstance grantSplit() {
        final var grant = capacity.grant(QWEN4, SESSION, now());
        assertThat(grant).isInstanceOf(OnNewSplitInstance.class);
        return (OnNewSplitInstance) grant;
    }

    private void awaitLeaseState(final OnNewSplitInstance split, final LeaseState state) {
        await().atMost(WAIT).until(() -> leaseStore.snapshot(split.lease()).state() == state);
    }

    private static FreeMemoryBytes free(final int gibibytes) {
        return new FreeMemoryBytes((long) gibibytes << 30);
    }

    /** An active 16 GiB board, number {@code number}, that runs llama.cpp. */
    private static Worker board(final int number) {
        return new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f" + number)),
                new WorkerName("board-" + number),
                URI.create("http://192.0.2.1" + number + ":8083"),
                Path.of("/etc/deck/board-" + number + ".key"),
                gib(16),
                ACTIVE,
                Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key"))
        );
    }
}
