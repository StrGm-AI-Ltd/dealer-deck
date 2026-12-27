package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.LockAssertions.assertWaitsForTheServersLock;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.STOP_TO_MAKE_ROOM;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.WAIT_FOR_START;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static com.strgmai.worker.api.model.ModelFileState.PRESENT;
import static java.util.Map.entry;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseEnded;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseFailed;
import com.strgmai.deck.local.service.capacity.LocalCapacity.LeaseMoved;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnFreeInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnNewInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.OnNewSplitInstance;
import com.strgmai.deck.local.service.capacity.LocalCapacity.Refused;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LeaseStore;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.TokenPrices;
import com.strgmai.types.WorkerModelName;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Where a new instance goes, which free instance a lease reuses, and what the view keeps when reconciliation refreshes it. */
@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class LocalCapacityTest {
    private static final Instant EARLIER = Instant.parse("2026-12-12T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-12T11:00:00Z");
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    /** How long a worker's last report counts once its readings fail. */
    private static final Duration REPORT_RETENTION = Duration.ofSeconds(90);
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final WorkerId BOARD_2 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2")
    );
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    private static final ModelProfileId LARGE = new ModelProfileId("boards/qwen3.8-27b");
    /** The profiles' models, by their upstream names, which are their workers' names for them (D403). */
    private static final WorkerModelName SMALL_MODEL = new WorkerModelName("qwen3-8b");
    private static final WorkerModelName LARGE_MODEL = new WorkerModelName("qwen3.8-27b");
    private static final WorkerModelName HUGE_MODEL = new WorkerModelName("qwen4-35b-a3b");
    /** What each worker's program reports unless a test says otherwise: every profile's model's files present. */
    private static final WorkerModelFiles EVERY_MODELS_FILES = new WorkerModelFiles(Map.of(
            SMALL_MODEL, PRESENT,
            LARGE_MODEL, PRESENT,
            HUGE_MODEL, PRESENT
    ));
    private static final LocalProfileNeeds SIX_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(6));
    private static final LocalProfileNeeds TEN_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(10));
    /** The session every lease here has, unless a test says otherwise. */
    private static final SessionRef SESSION = new SessionRef("agent-a/s-1");
    private static final SessionRef OTHER_SESSION = new SessionRef("agent-b/s-1");
    /** What each worker reads free unless a test says otherwise: more than any board has, so the plan decides. */
    private static final FreeMemoryBytes PLENTY_OF_MEMORY = new FreeMemoryBytes(1L << 40);
    private static final ConfigurationRevision FIRST_REVISION =
            new ConfigurationRevision("3f9c2a7b1d04");
    private static final ConfigurationRevision SECOND_REVISION =
            new ConfigurationRevision("a1b2c3d4e5f6");
    private static final LocalProfileNeeds TWENTY_SEVEN_GIB =
            new LocalProfileNeeds(LLAMA_CPP, gib(27));
    private static final InferenceServerAddress ADDRESS = new InferenceServerAddress("192.0.2.11:20000");

    /** The server's lock, which the view takes itself. */
    private final Object lock = new Object();
    private final LeaseStore leaseStore = new LeaseStore(lock);
    private final LocalCapacity capacity = new LocalCapacity(
            lock,
            leaseStore,
            gib(1),
            REPORT_RETENTION
    );
    /** How many sessions the leases here have had, so each lease gets a session of its own. */
    private int sessionCount;

    /**
     * No caller can skip the server's lock, or take another: each public method takes the lock itself, so a call waits for
     * it. A public method missing from the list fails the test, so a new one is checked too.
     */
    @Test
    void everyPublicMethodWaitsForTheServersLock() throws InterruptedException {
        refresh(List.of(board1(), board2()), List.of());
        final var started = newInstance();
        final var waitedFor = newInstance();
        final var failed = newInstance();
        final var given = newInstance();
        final var startedLease = requireNonNull(started.lease());
        final var waitedForLease = requireNonNull(waitedFor.lease());
        // in an order where each call's arguments are still valid
        final List<Map.Entry<String, Runnable>> calls = List.of(
                entry("lastChange", capacity::lastChange),
                entry("mainWorkerOf", () -> capacity.mainWorkerOf(started)),
                entry("workerOf", () -> capacity.workerOf(started.parts().getFirst())),
                entry("canPlace", () -> capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)),
                entry("couldEverHold", () -> capacity.couldEverHold(SIX_GIB)),
                entry(
                        "waitsForACopy",
                        () -> capacity.waitsForACopy(SMALL, SMALL_MODEL, SIX_GIB)
                ),
                entry(
                        "hasWorkerHoldingModelFiles",
                        () -> capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)
                ),
                entry("refuse", () -> capacity.refuse(BOARD_1, LARGE, MAIN)),
                entry("placementFor", () -> capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)),
                entry("reportReading", () -> reportFreeMemory(BOARD_1, PLENTY_OF_MEMORY)),
                entry("reportLinkDown", () -> capacity.reportLinkDown(BOARD_1, NOW)),
                entry("idsWithOperationUnderWay", capacity::idsWithOperationUnderWay),
                entry("isLoaded", () -> capacity.isLoaded(SMALL)),
                entry("grant", () -> capacity.grant(profile(LARGE), OTHER_SESSION, NOW)),
                entry("runningLease", () -> capacity.runningLease(startedLease.id())),
                entry("markStarting", () -> capacity.markStarting(started)),
                entry("markRunning", () -> capacity.markRunning(started, ADDRESS)),
                entry("finishStart", () -> capacity.finishStart(waitedFor)),
                entry("failStart", () -> capacity.failStart(failed, List.of(), true, NOW)),
                entry(
                        "relocate",
                        () -> capacity.relocate(
                                given,
                                placementOf(given),
                                SMALL,
                                SMALL_MODEL,
                                SIX_GIB,
                                ExcludedWorkers.NONE,
                                NOW
                        )
                ),
                entry(
                        "relocateLeaseOfFailedStart",
                        () -> capacity.relocateLeaseOfFailedStart(
                                given,
                                List.of(),
                                false,
                                SMALL,
                                SMALL_MODEL,
                                SIX_GIB,
                                ExcludedWorkers.NONE,
                                NOW
                        )
                ),
                entry(
                        "relocateSplit",
                        () -> capacity.relocateSplit(
                                given,
                                List.of(),
                                SMALL,
                                SMALL_MODEL,
                                SIX_GIB,
                                ExcludedWorkers.NONE,
                                NOW
                        )
                ),
                entry("releaseLease", () -> capacity.releaseLease(startedLease.id(), NOW)),
                entry("evictLease", () -> capacity.evictLease(waitedForLease.id(), NOW)),
                entry("refresh", () -> capacity.refresh(List.of(board1(), board2()), List.of(), capacity.lastChange(), NOW)),
                entry("remove", () -> capacity.remove(started)),
                entry("forgetReading", () -> capacity.forgetReading(BOARD_2, NOW))
        );
        final var publicMethods = Arrays.stream(LocalCapacity.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .map(Method::getName)
                .collect(toSet());

        assertThat(calls)
                .extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrderElementsOf(publicMethods);
        for (final var call : calls) {
            assertWaitsForTheServersLock(lock, call.getKey(), call.getValue());
        }
    }

    /** A free running instance takes the lease, which is ready at once: no wait begins. */
    @Test
    void aGrantOnAFreeRunningInstanceIsReadyAtOnce() {
        refresh(List.of(board1()), List.of(running(record(1, SMALL, EARLIER, null))));

        final var grant = capacity.grant(profile(SMALL), SESSION, NOW);

        assertThat(grant).isInstanceOfSatisfying(OnFreeInstance.class, onFree -> {
            assertThat(onFree.stateFound()).isEqualTo(RUNNING);
            assertThat(onFree.workerToAsk()).isNull();
            assertThat(onFree.instance().lease()).isSameAs(onFree.lease());
            assertThat(leaseStore.snapshot(onFree.lease()).state()).isEqualTo(READY);
        });
    }

    /** An instance found starting, with nothing waiting for it, has a wait for its start begun with the lease. */
    @Test
    void aGrantOnAnInstanceFoundStartingBeginsTheWaitForIt() {
        refresh(List.of(board1()), List.of(record(1, SMALL, EARLIER, null)));

        final var grant = capacity.grant(profile(SMALL), SESSION, NOW);

        assertThat(grant).isInstanceOfSatisfying(OnFreeInstance.class, onFree -> {
            assertThat(onFree.stateFound()).isEqualTo(STARTING);
            assertThat(onFree.workerToAsk()).isEqualTo(board1());
            assertThat(onFree.instance().hasOperationUnderWay()).isTrue();
            assertThat(leaseStore.snapshot(onFree.lease()).state()).isEqualTo(LOADING);
        });
    }

    /** With no free instance, the lease gets a new one, reserved where there's room, with its start under way. */
    @Test
    void aGrantWithNoFreeInstanceReservesANewOne() {
        refresh(List.of(board1()), List.of());

        final var grant = capacity.grant(profile(SMALL), SESSION, NOW);

        assertThat(grant).isInstanceOfSatisfying(OnNewInstance.class, onNew -> {
            assertThat(onNew.placement().worker().id()).isEqualTo(BOARD_1);
            assertThat(onNew.instance().lease()).isSameAs(onNew.lease());
            assertThat(onNew.instance().state()).isEqualTo(PLANNED);
            assertThat(onNew.instance().hasOperationUnderWay()).isTrue();
        });
    }

    /** With no room anywhere, the lease is refused, naming the leases in the way, and nothing is registered. */
    @Test
    void aGrantWithNoRoomIsRefusedAndRegistersNothing() {
        refresh(List.of(board1()), List.of(running(record(1, LARGE, EARLIER, null))));
        final var holder = ((OnFreeInstance) capacity.grant(profile(LARGE), SESSION, NOW)).lease();

        final var grant = capacity.grant(profile(LARGE), OTHER_SESSION, NOW);

        assertThat(grant).isEqualTo(new Refused(List.of(holder.id()), List.of()));
        assertThat(leaseStore.activeLeases()).containsExactly(holder);
    }

    /** Releasing or evicting a lease ends it and frees its instance, whose id comes back, to record its last use. */
    @Test
    void anEndedLeaseFreesItsInstance() {
        refresh(
                List.of(board1()),
                List.of(running(record(1, SMALL, EARLIER, null)), running(record(2, SMALL, EARLIER, null)))
        );
        final var released = ((OnFreeInstance) capacity.grant(profile(SMALL), SESSION, NOW)).lease();
        final var evicted = ((OnFreeInstance) capacity.grant(profile(SMALL), OTHER_SESSION, NOW)).lease();

        final var releasedInstanceId = capacity.releaseLease(released.id(), LATER);
        final var eviction = capacity.evictLease(evicted.id(), LATER);

        assertThat(releasedInstanceId).isPresent();
        assertThat(eviction.lease().state()).isEqualTo(EVICTED);
        assertThat(eviction.usedInstanceId()).isNotNull();
        assertThat(leaseStore.activeLeases()).isEmpty();
        assertThat(capacity.modelInstances()).allSatisfy(instance -> assertThat(instance.lease()).isNull());
    }

    /** A lease that has no instance any more frees nothing. */
    @Test
    void aLeaseWithNoInstanceFreesNothing() {
        final var lease = lease(SMALL);

        assertThat(capacity.evictLease(lease.id(), NOW).usedInstanceId()).isNull();
        assertThat(capacity.releaseLease(lease.id(), NOW)).isEmpty();
    }

    /** A chat finds its lease's instance once it runs, with its worker and address; none while it loads; none once ended. */
    @Test
    void aChatFindsItsLeasesInstanceOnceItRuns() {
        refresh(List.of(board1()), List.of(record(1, SMALL, EARLIER, null)));
        final var onFree = (OnFreeInstance) capacity.grant(profile(SMALL), SESSION, NOW);
        final var leaseId = onFree.lease().id();
        assertThat(capacity.runningLease(leaseId)).isEmpty();

        capacity.markRunning(onFree.instance(), ADDRESS);

        assertThat(capacity.runningLease(leaseId)).hasValueSatisfying(runningLease -> {
            assertThat(runningLease.lease()).isSameAs(onFree.lease());
            assertThat(runningLease.instanceId()).isEqualTo(onFree.instance().id());
            assertThat(runningLease.mainWorker().id()).isEqualTo(BOARD_1);
            assertThat(runningLease.address()).isEqualTo(ADDRESS);
        });
        assertThat(leaseStore.snapshot(onFree.lease()).state()).isEqualTo(READY);
        assertThat(onFree.instance().hasOperationUnderWay()).isFalse();
        capacity.releaseLease(leaseId, LATER);
        assertThatThrownBy(() -> capacity.runningLease(leaseId)).isInstanceOf(LeaseInactiveException.class);
    }

    /**
     * A failed start fails its lease. Its instance stays, stopping, if a worker may run it, and leaves the view if no worker
     * was asked to start it.
     */
    @Test
    void aFailedStartFailsItsLeaseAndLeavesTheInstanceStoppingOrGone() {
        refresh(List.of(board1()), List.of());
        final var mayRun = (OnNewInstance) capacity.grant(profile(SMALL), SESSION, NOW);
        final var neverAsked = (OnNewInstance) capacity.grant(profile(SMALL), OTHER_SESSION, NOW);

        assertThat(capacity.failStart(mayRun.instance(), List.of(), true, LATER)).containsSame(mayRun.lease());
        assertThat(capacity.failStart(neverAsked.instance(), List.of(), false, LATER)).containsSame(neverAsked.lease());

        assertThat(leaseStore.activeLeases()).isEmpty();
        assertThat(mayRun.instance().state()).isEqualTo(STOPPING);
        assertThat(mayRun.instance().lease()).isNull();
        assertThat(capacity.modelInstances()).containsExactly(mayRun.instance());
    }

    /** A worker that couldn't take a new instance gives it up: its lease moves to another worker, or fails, or had ended. */
    @Test
    void aRelocationMovesTheLeaseOrFailsItOrHasNothingToPlace() {
        refresh(List.of(board1(), board2()), List.of());
        final var first = (OnNewInstance) capacity.grant(profile(SMALL), SESSION, NOW);
        final var firstWorkerId = first.placement().worker().id();

        final var relocationResult = capacity.relocate(
                first.instance(),
                first.placement(),
                SMALL,
                SMALL_MODEL,
                SIX_GIB,
                ExcludedWorkers.NONE.withEveryPartOf(firstWorkerId),
                LATER
        );

        assertThat(relocationResult).isInstanceOfSatisfying(LeaseMoved.class, moved -> {
            assertThat(moved.lease()).isSameAs(first.lease());
            assertThat(moved.nextPlacement().worker().id()).isNotEqualTo(firstWorkerId);
            assertThat(moved.nextInstance().lease()).isSameAs(first.lease());
        });
        final var moved = (LeaseMoved) relocationResult;
        assertThat(capacity.relocate(
                moved.nextInstance(),
                moved.nextPlacement(),
                SMALL,
                SMALL_MODEL,
                SIX_GIB,
                ExcludedWorkers.NONE.withEveryPartOf(BOARD_1).withEveryPartOf(BOARD_2),
                LATER
        ))
                .isEqualTo(new LeaseFailed(first.lease()));
        assertThat(leaseStore.snapshot(first.lease()).state()).isEqualTo(EVICTED);
        final var ended = (OnNewInstance) capacity.grant(profile(SMALL), OTHER_SESSION, LATER);
        capacity.releaseLease(ended.lease().id(), LATER);
        assertThat(capacity.relocate(
                ended.instance(),
                ended.placement(),
                SMALL,
                SMALL_MODEL,
                SIX_GIB,
                ExcludedWorkers.NONE,
                LATER
        ))
                .isEqualTo(new LeaseEnded());
        assertThat(capacity.modelInstances()).isEmpty();
    }

    /** A refresh fails the leases of instances that have gone, and evicts those on a disabled worker, whose instances stop. */
    @Test
    void aRefreshFailsTheLeasesOfGoneInstancesAndEvictsThoseOnADisabledWorker() {
        final var gone = running(record(1, SMALL, EARLIER, null));
        final var onDisabledWorker = onBoard2(running(record(2, LARGE, EARLIER, null)));
        refresh(List.of(board1(), board2()), List.of(gone, onDisabledWorker));
        final var goneLease = ((OnFreeInstance) capacity.grant(profile(SMALL), SESSION, NOW)).lease();
        final var evictedLease = ((OnFreeInstance) capacity.grant(profile(LARGE), SESSION, NOW)).lease();

        final var refresh = capacity.refresh(
                List.of(board1(), worker(BOARD_2, "board-2", DISABLED, true)),
                List.of(onDisabledWorker),
                capacity.lastChange(),
                LATER
        );

        assertThat(refresh.failedLeases()).containsExactly(goneLease);
        assertThat(refresh.evictedLeases()).containsExactly(evictedLease);
        assertThat(refresh.leavingInstances())
                .extracting(LiveModelInstance::id)
                .containsExactly(onDisabledWorker.id());
        assertThat(refresh.leavingInstances().getFirst().state()).isEqualTo(STOPPING);
        assertThat(leaseStore.activeLeases()).isEmpty();
    }

    /** Until reconciliation has found the workers, every profile can be placed, whatever its size. */
    @Test
    void untilTheWorkersAreFoundEveryProfileCanBePlaced() {
        final var tooLarge = new LocalProfileNeeds(LLAMA_CPP, gib(100));
        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, tooLarge)).isTrue();
        assertThat(capacity.couldEverHold(tooLarge)).isTrue();

        refresh(List.of(board1()), List.of());

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, tooLarge)).isFalse();
        assertThat(capacity.couldEverHold(tooLarge)).isFalse();
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isTrue();
    }

    @Test
    void aNewInstanceGoesOnAnActiveBoardThatMayRunItsEngineWithRoom() {
        refresh(
                List.of(
                        worker(BOARD_1, "board-1", DISABLED, true),
                        worker(BOARD_2, "board-2", ACTIVE, true)
                ),
                List.of()
        );

        final var placementOfTheSmallProfile = capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB);
        assertThat(placementOfTheSmallProfile).hasValueSatisfying(placement -> {
            assertThat(placement.worker().id()).isEqualTo(BOARD_2);
            assertThat(placement.victims()).isEmpty();
        });
    }

    @Test
    void aBoardWithoutTheEngineOrTooSmallTakesNothing() {
        refresh(List.of(worker(BOARD_1, "board-1", ACTIVE, false)), List.of());

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        assertThat(capacity.placementFor(
                LARGE,
                LARGE_MODEL,
                new LocalProfileNeeds(LLAMA_CPP, gib(20))
        )).isEmpty();
    }

    @Test
    void anInstanceWithALeaseKeepsItsMemoryAndIdleOnesAreStoppedTheOneUnusedLongestFirst() {
        final var recentlyUsed = record(1, SMALL, EARLIER, LATER);
        final var unusedLongest = record(2, SMALL, EARLIER, EARLIER);
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(recentlyUsed, unusedLongest)
        );

        // 14 GiB, with two idle 6 GiB instances: one must go for 6 GiB more, and both for 10
        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB).orElseThrow().victims())
                .extracting(LiveModelInstance::id)
                .containsExactly(unusedLongest.id());
        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB).orElseThrow().victims())
                .extracting(LiveModelInstance::id)
                .containsExactly(unusedLongest.id(), recentlyUsed.id());

        capacity.freeInstanceOf(SMALL, SESSION).orElseThrow().attach(lease(SMALL));
        capacity.freeInstanceOf(SMALL, SESSION).orElseThrow().attach(lease(SMALL));
        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        // ending one of the two leases is enough
        assertThat(capacity.leasesInTheWay(SMALL, SMALL_MODEL, SIX_GIB)).hasSize(1);
    }

    @Test
    void aLeaseReusesTheFreeInstanceOfItsProfileUnusedLongest() {
        final var recentlyUsed = record(1, SMALL, EARLIER, LATER);
        final var unusedLongest = record(2, SMALL, EARLIER, null);
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(recentlyUsed, unusedLongest, record(3, LARGE, EARLIER, null))
        );

        assertThat(capacity.freeInstanceOf(SMALL, SESSION))
                .map(LiveModelInstance::id)
                .contains(unusedLongest.id());
        assertThat(capacity.freeInstanceOf(new ModelProfileId("boards/other"), SESSION)).isEmpty();
    }

    /** An instance's MAIN part is on a worker the view knows; one on a worker it doesn't is a broken invariant. */
    @Test
    void anInstancesMainWorkerIsTheOneItsMainPartIsOn() {
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(record(1, SMALL, EARLIER, null))
        );
        final var instance = capacity.modelInstances().getFirst();

        assertThat(capacity.mainWorkerOf(instance).id()).isEqualTo(BOARD_1);
        refresh(List.of(), List.of(record(1, SMALL, EARLIER, null)));
        assertThatThrownBy(() -> capacity.mainWorkerOf(instance))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("which DECK doesn't know");
    }

    /** A plan an earlier run left, which no worker was asked to start, takes no lease; one whose start is under way does (#412). */
    @Test
    void aPlanLeftByAnEarlierRunTakesNoLease() {
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(planned(record(1, SMALL, EARLIER, null)))
        );

        assertThat(capacity.freeInstanceOf(SMALL, SESSION)).isEmpty();

        final var lease = lease(SMALL);
        final var startUnderWay = capacity.reserve(
                capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB).orElseThrow(),
                SMALL,
                gib(6),
                lease,
                NOW
        );
        startUnderWay.detach(NOW);
        assertThat(capacity.freeInstanceOf(SMALL, SESSION)).containsSame(startUnderWay);
    }

    /**
     * A lease takes the free instance its session used last, whose cache may still hold its prompt; another session's
     * lease takes the one unused longest (#171).
     */
    @Test
    void aLeaseTakesTheFreeInstanceItsSessionUsedLast() {
        final var unusedLongest = running(record(1, SMALL, EARLIER, null));
        final var usedBySession = running(record(2, SMALL, EARLIER, null));
        refresh(List.of(board1()), List.of(unusedLongest, usedBySession));
        final var instance = capacity.modelInstances().stream()
                .filter(liveInstance -> liveInstance.id().equals(usedBySession.id()))
                .findFirst()
                .orElseThrow();
        final var endedLease = lease(SMALL, SESSION);
        instance.attach(endedLease);
        instance.detach(LATER);
        leaseStore.release(endedLease.id());

        assertThat(capacity.freeInstanceOf(SMALL, SESSION))
                .map(LiveModelInstance::id)
                .contains(usedBySession.id());
        assertThat(capacity.freeInstanceOf(SMALL, OTHER_SESSION))
                .map(LiveModelInstance::id)
                .contains(unusedLongest.id());
    }

    /** Of the instances a session used, its next lease takes the one it used last (#171). */
    @Test
    void aLeaseTakesTheInstanceItsSessionUsedMostRecently() {
        final var usedEarlier = running(record(1, SMALL, EARLIER, null));
        final var usedLater = running(record(2, SMALL, EARLIER, null));
        refresh(List.of(board1()), List.of(usedEarlier, usedLater));
        servedSession(usedEarlier.id(), EARLIER);
        servedSession(usedLater.id(), LATER);

        assertThat(capacity.freeInstanceOf(SMALL, SESSION))
                .map(LiveModelInstance::id)
                .contains(usedLater.id());
    }

    /** A lease that ended before its instance ran leaves no preference: the instance's cache holds nothing of its prompt. */
    @Test
    void aLeaseThatEndedBeforeItsInstanceRanLeavesNoPreference() {
        final var stillStarting = record(1, SMALL, EARLIER, null);
        final var running = running(record(2, SMALL, LATER, null));
        refresh(List.of(board1()), List.of(stillStarting, running));
        servedSession(stillStarting.id(), NOW);

        assertThat(capacity.freeInstanceOf(SMALL, SESSION))
                .map(LiveModelInstance::id)
                .contains(running.id());
    }

    /** A new instance goes on the board with the fewest instances, not the first with room (#171, D412). */
    @Test
    void aNewInstanceGoesOnTheBoardWithTheFewestInstances() {
        refresh(
                List.of(board1(), board2()),
                List.of(record(1, SMALL, EARLIER, null))
        );

        assertThat(placedOn(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB))).contains(BOARD_2);
    }

    /** Between boards with as many instances, a new one goes on the one with the most free memory. */
    @Test
    void betweenBoardsWithAsManyInstancesTheOneWithTheMostFreeMemoryWins() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(10));
        reportFreeMemory(BOARD_2, free(13));

        assertThat(placedOn(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB))).contains(BOARD_2);
    }

    /** Where room must be made, it's made on the board with the fewest instances too (D412). */
    @Test
    void roomIsMadeOnTheBoardWithTheFewestInstances() {
        final var largeOnBoard2 = onBoard2(running(record(3, LARGE, EARLIER, null)));
        refresh(
                List.of(board1(), board2()),
                List.of(
                        running(record(1, SMALL, EARLIER, null)),
                        running(record(2, SMALL, EARLIER, null)),
                        largeOnBoard2
                )
        );

        final var placementOfTheLargeProfile = capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB);
        assertThat(placementOfTheLargeProfile).hasValueSatisfying(placement -> {
            assertThat(placement.worker().id()).isEqualTo(BOARD_2);
            assertThat(placement.victims())
                    .extracting(LiveModelInstance::id)
                    .containsExactly(largeOnBoard2.id());
        });
    }

    /**
     * A board's free memory is the least of DECK's plan and its last reading of its real free memory, less what's
     * planned or starting there (D408, D411): a board that reads less than planned gets no instance it can't hold.
     */
    @Test
    void aBoardsReadingLimitsWhatGoesOnIt() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(5));
        reportFreeMemory(BOARD_2, free(13));

        final var placement = capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB).orElseThrow();
        assertThat(placement.worker().id()).isEqualTo(BOARD_2);
        capacity.reserve(placement, SMALL, gib(6), lease(SMALL), NOW);

        // 13 GiB read, 6 planned: 7 left for another, though the plan has 8
        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB))
                .hasValueSatisfying(next -> assertThat(next.worker().id()).isEqualTo(BOARD_2));
    }

    /** A board that gave no reading of its free memory gets nothing, and no lease there is named as in the way (D411). */
    @Test
    void aBoardWithoutAReadingGetsNothing() {
        refresh(List.of(board1(), board2()), List.of(running(record(1, SMALL, EARLIER, null))));
        capacity.modelInstances().getFirst().attach(lease(SMALL));
        capacity.forgetReading(BOARD_2, NOW);

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(placedOn(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB))).contains(BOARD_1);
        assertThat(capacity.placementFor(
                SMALL,
                SMALL_MODEL,
                SIX_GIB,
                ExcludedWorkers.NONE.withEveryPartOf(BOARD_1)
        )).isEmpty();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, TEN_GIB)).hasSize(1);
        capacity.forgetReading(BOARD_1, NOW);
        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
    }

    /** A lease takes a model already loaded before one still loading, however long that one has been unused (D270). */
    @Test
    void aLeaseReusesARunningInstanceBeforeOneStillLoading() {
        final var loadingUnusedLongest = record(1, SMALL, EARLIER, null);
        final var runningUsedRecently = running(record(2, SMALL, EARLIER, LATER));
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(loadingUnusedLongest, runningUsedRecently)
        );

        assertThat(capacity.freeInstanceOf(SMALL, SESSION))
                .map(LiveModelInstance::id)
                .contains(runningUsedRecently.id());
    }

    @Test
    void aReservationMarksItsVictimsStoppingAndEveryoneBusy() {
        final var idle = record(1, SMALL, EARLIER, null);
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(idle, record(2, SMALL, EARLIER, null))
        );
        final var placement = capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB).orElseThrow();
        final var lease = lease(LARGE);

        final var reserved = capacity.reserve(placement, LARGE, gib(10), lease, NOW);

        assertThat(reserved.hasOperationUnderWay()).isTrue();
        assertThat(reserved.lease()).isSameAs(lease);
        assertThat(capacity.instanceLeasedBy(lease.id())).contains(reserved);
        assertThat(placement.victims()).allSatisfy(victim -> {
            assertThat(victim.state()).isEqualTo(STOPPING);
            assertThat(victim.hasOperationUnderWay()).isTrue();
        });
        final var underWay = Stream.concat(placement.victims().stream(), Stream.of(reserved))
                .map(LiveModelInstance::id)
                .toList();
        // the new instance is among them from its reservation, before its plan is recorded (#420)
        assertThat(capacity.idsWithOperationUnderWay()).containsExactlyInAnyOrderElementsOf(underWay);
        // DECK chose its id, as PostgreSQL's uuidv7() would have
        assertThat(reserved.id().value().version()).isEqualTo(7);
    }

    @Test
    void aRefreshKeepsWorkUnderWayAndLeasesAndReturnsTheLeasesOfInstancesThatHaveGone() {
        final var kept = record(1, SMALL, EARLIER, null);
        final var gone = record(2, LARGE, EARLIER, null);
        refresh(List.of(worker(BOARD_1, "board-1", ACTIVE, true)), List.of(kept, gone));
        final var keptLease = lease(SMALL);
        final var goneLease = lease(LARGE);
        capacity.freeInstanceOf(SMALL, SESSION).orElseThrow().attach(keptLease);
        capacity.freeInstanceOf(LARGE, SESSION).orElseThrow().attach(goneLease);
        final var underWay = capacity.reserve(
                new ModelInstancePlacement(worker(BOARD_1, "board-1", ACTIVE, true), List.of()),
                SMALL,
                gib(6),
                lease(SMALL),
                NOW
        );

        final var goneLeases = refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(running(kept))
        );

        assertThat(goneLeases).containsExactly(goneLease);
        assertThat(capacity.modelInstances()).contains(underWay);
        assertThat(capacity.instanceLeasedBy(keptLease.id()))
                .hasValueSatisfying(instance -> assertThat(instance.state()).isEqualTo(RUNNING));
        assertThat(capacity.isLoaded(SMALL)).isTrue();
        assertThat(capacity.isLoaded(LARGE)).isFalse();
    }

    /** One left stopping with nothing under way, as a make-room stop that timed out leaves it, holds its memory (#401). */
    @Test
    void anInstanceThatIsNeitherIdleNorLeasedKeepsItsMemory() {
        refresh(List.of(board1()), List.of(stopping(record(1, LARGE, EARLIER, null))));

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(capacity.placementFor(
                LARGE,
                LARGE_MODEL,
                new LocalProfileNeeds(LLAMA_CPP, gib(4))
        )).isPresent();
    }

    /** 14 GiB, with 6 GiB stopping and 6 GiB idle: stopping the idle one frees 8 GiB, not 10, so nothing is placed (#401). */
    @Test
    void idleInstancesThatWouldntFreeEnoughAreLeftRunning() {
        refresh(
                List.of(board1()),
                List.of(
                        stopping(record(1, SMALL, EARLIER, null)),
                        running(record(2, SMALL, EARLIER, null))
                )
        );

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
    }

    /** A start that finished after reconciliation read the records isn't undone by them (#406). */
    @Test
    void aRefreshLeavesAnInstanceChangedSinceTheRecordsWereReadAsTheServerKnowsIt() {
        final var starting = record(1, SMALL, EARLIER, null);
        refresh(List.of(board1()), List.of(starting));
        final var readAfter = capacity.lastChange();
        final var instance = capacity.modelInstances().getFirst();
        instance.setState(RUNNING);

        capacity.refreshFrom(List.of(board1()), List.of(starting), readAfter);
        assertThat(instance.state()).isEqualTo(RUNNING);

        // records read after every change are taken as they are
        refresh(List.of(board1()), List.of(stopping(starting)));
        assertThat(instance.state()).isEqualTo(STOPPING);
    }

    /** A start whose work finished after the records were read counts as a change: its record may not show it yet (#406). */
    @Test
    void anInstanceWhoseWorkFinishedSinceTheRecordsWereReadIsLeftAsTheServerKnowsIt() {
        final var starting = record(1, SMALL, EARLIER, null);
        refresh(List.of(board1()), List.of(starting));
        final var instance = capacity.modelInstances().getFirst();
        instance.begin(WAIT_FOR_START);
        instance.setState(RUNNING);
        final var readAfter = capacity.lastChange();
        instance.finishOperation(Set.of(WAIT_FOR_START));

        capacity.refreshFrom(List.of(board1()), List.of(starting), readAfter);

        assertThat(instance.state()).isEqualTo(RUNNING);
    }

    /** An instance a failed start removed after reconciliation read the records isn't added back from them (#406). */
    @Test
    void aRefreshDoesntBringBackAnInstanceRemovedSinceTheRecordsWereRead() {
        final var failed = record(1, SMALL, EARLIER, null);
        refresh(List.of(board1()), List.of(failed));
        final var readAfter = capacity.lastChange();
        capacity.remove(capacity.modelInstances().getFirst());

        capacity.refreshFrom(List.of(board1()), List.of(failed), readAfter);

        assertThat(capacity.modelInstances()).isEmpty();
    }

    /** An instance with a lease takes no second one, and isn't stopped to make room: both would be bugs, so both throw. */
    @Test
    void aBusyInstanceTakesNoLeaseAndIsntStoppedToMakeRoom() {
        refresh(List.of(board1()), List.of(running(record(1, LARGE, EARLIER, null))));
        final var instance = capacity.modelInstances().getFirst();
        instance.attach(lease(LARGE));
        final var placementOverIt = new ModelInstancePlacement(board1(), List.of(instance));

        assertThatThrownBy(() -> instance.attach(lease(LARGE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("it isn't free");
        assertThatThrownBy(() -> capacity.reserve(placementOverIt, SMALL, gib(6), lease(SMALL), NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("can't be stopped to make room: it isn't idle");
        assertThat(instance.state()).isEqualTo(RUNNING);
        assertThat(capacity.modelInstances()).hasSize(1);
    }

    /** A victim marked stopping whose stop was never asked for, after a failed make-room, is in line with its record again (#404). */
    @Test
    void aRefreshBringsAnInstanceThatDriftedFromItsRecordBackInLine() {
        final var victimRecord = running(record(1, LARGE, EARLIER, null));
        refresh(List.of(board1()), List.of(victimRecord));
        final var placement = capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB).orElseThrow();
        final var reserved = capacity.reserve(placement, LARGE, gib(10), lease(LARGE), NOW);
        // the make-room failed before it reached the victim
        capacity.remove(reserved);
        placement.victims().getFirst().finishOperation(Set.of(STOP_TO_MAKE_ROOM));

        refresh(List.of(board1()), List.of(victimRecord));

        assertThat(capacity.modelInstances()).singleElement()
                .satisfies(instance -> {
                    assertThat(instance.state()).isEqualTo(RUNNING);
                    assertThat(instance.isIdle()).isTrue();
                });
    }

    /** Board 1 holds two 6 GiB leases and board 2 one 10 GiB lease: ending board 2's alone makes room for 10 GiB (#405). */
    @Test
    void theLeasesInTheWayAreTheFewestOnOneBoard() {
        refresh(
                List.of(board1(), board2()),
                List.of(
                        running(record(1, SMALL, EARLIER, null)),
                        running(record(2, SMALL, EARLIER, null)),
                        onBoard2(running(record(3, LARGE, EARLIER, null)))
                )
        );
        capacity.modelInstances().forEach(instance -> instance.attach(lease(instance.profileId())));
        final var largeLease = capacity.modelInstances().stream()
                .filter(instance -> instance.profileId().equals(LARGE))
                .findFirst()
                .map(LiveModelInstance::lease)
                .orElseThrow();

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, TEN_GIB))
                .containsExactly(largeLease.id());
    }

    /** 14 GiB with a 6 GiB lease and a 6 GiB idle instance: ending the lease and stopping both frees 10 GiB (#405). */
    @Test
    void theLeasesInTheWayCountTheIdleInstancesThatWouldBeStoppedToo() {
        refresh(
                List.of(board1()),
                List.of(
                        running(record(1, SMALL, EARLIER, null)),
                        running(record(2, SMALL, EARLIER, null))
                )
        );
        capacity.modelInstances().getFirst().attach(lease(SMALL));

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, TEN_GIB)).hasSize(1);
    }

    /** A lease whose instance is still loading frees nothing when it ends, so it isn't named (#405). */
    @Test
    void aLeaseWhoseInstanceIsStillLoadingIsntInTheWay() {
        refresh(List.of(board1()), List.of());
        capacity.reserve(
                new ModelInstancePlacement(board1(), List.of()),
                LARGE,
                gib(10),
                lease(LARGE),
                NOW
        );

        assertThat(capacity.placementFor(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, TEN_GIB)).isEmpty();
    }

    /**
     * A profile no 14 GiB board can hold alone can be placed if a split over the boards could hold it, by their size, with
     * 1 GiB of overhead for the second board (D409): 27 GiB fits two boards, 28 doesn't. A board that refused only the
     * profile's MAIN part still helps its split; one that refused both roles doesn't count for it, though the boards
     * could still hold it (D424).
     */
    @Test
    void aProfileOnlyASplitCanHoldCanBePlacedOverTheBoardsThatHaventRefusedIt() {
        refresh(List.of(board1(), board2()), List.of());
        final var twentySevenGib = new LocalProfileNeeds(LLAMA_CPP, gib(27));
        final var twentyEightGib = new LocalProfileNeeds(LLAMA_CPP, gib(28));

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentySevenGib)).isTrue();
        assertThat(capacity.couldEverHold(twentySevenGib)).isTrue();
        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentyEightGib)).isFalse();
        assertThat(capacity.couldEverHold(twentyEightGib)).isFalse();

        capacity.refuse(BOARD_2, LARGE, MAIN);
        // a board that refused a MAIN start may still help (D424)
        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentySevenGib)).isTrue();
        capacity.refuse(BOARD_2, LARGE, HELPER);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentySevenGib)).isFalse();
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, twentySevenGib)).isTrue();
        assertThat(capacity.couldEverHold(twentySevenGib)).isTrue();
    }

    /** A board's refusals last while it reports the same configuration revision, or none each time (D426). */
    @ParameterizedTest
    @MethodSource("unchangedRevisions")
    void aBoardsRefusalsLastWhileWhatItReportsOfItsRevisionStaysTheSame(
            final @Nullable ConfigurationRevision revision
    ) {
        refresh(List.of(board1(), board2()), List.of());
        reportRevision(BOARD_2, revision);
        refuseLargeOnBoard2();

        reportRevision(BOARD_2, revision);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isFalse();
    }

    static Stream<Arguments> unchangedRevisions() {
        return Stream.of(Arguments.of(FIRST_REVISION), Arguments.of((Object) null));
    }

    /**
     * A board's refusals end when what it reports of its configuration revision changes (D426). That's a new revision,
     * or a revision that appears or goes, since only a restart of the worker changes it.
     */
    @ParameterizedTest
    @MethodSource("changedRevisions")
    void aBoardsRefusalsEndWhenWhatItReportsOfItsRevisionChanges(
            final @Nullable ConfigurationRevision before,
            final @Nullable ConfigurationRevision after
    ) {
        refresh(List.of(board1(), board2()), List.of());
        refuseLargeOnBoard2();
        reportRevision(BOARD_2, before);

        reportRevision(BOARD_2, after);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isTrue();
    }

    /** A board's changed configuration ends its own refusals only: another board's stay. */
    @Test
    void anotherBoardsRefusalsStayWhenABoardsConfigurationChanges() {
        refresh(List.of(board1(), board2()), List.of());
        capacity.refuse(BOARD_1, LARGE, MAIN);
        capacity.refuse(BOARD_1, LARGE, HELPER);
        reportRevision(BOARD_2, FIRST_REVISION);

        reportRevision(BOARD_2, SECOND_REVISION);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isFalse();
    }

    static Stream<Arguments> changedRevisions() {
        return Stream.of(
                Arguments.of(FIRST_REVISION, SECOND_REVISION),
                Arguments.of(null, FIRST_REVISION),
                Arguments.of(FIRST_REVISION, null)
        );
    }

    /**
     * A board that gives no reading for longer than the kept report lasts still has its last revision. So when it comes
     * back with a changed configuration, its refusals end: a board can take longer than that to reboot (D426).
     */
    @Test
    void aBoardsLastRevisionOutlivesTheKeptReport() {
        refresh(List.of(board1(), board2()), List.of());
        refuseLargeOnBoard2();
        reportRevision(BOARD_2, FIRST_REVISION);

        capacity.forgetReading(BOARD_2, NOW.plus(Duration.ofHours(1)));
        reportRevision(BOARD_2, SECOND_REVISION);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isTrue();
    }

    /** A changed configuration on a board with no refusals changes nothing. */
    @Test
    void aChangedConfigurationOnABoardWithoutRefusalsChangesNothing() {
        refresh(List.of(board1(), board2()), List.of());

        reportRevision(BOARD_2, FIRST_REVISION);
        reportRevision(BOARD_2, SECOND_REVISION);

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isTrue();
    }

    /** Board 2 refuses the large profile in both roles. Only a split over both boards could hold it, so none fits. */
    private void refuseLargeOnBoard2() {
        capacity.refuse(BOARD_2, LARGE, MAIN);
        capacity.refuse(BOARD_2, LARGE, HELPER);
        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, TWENTY_SEVEN_GIB)).isFalse();
    }

    /** {@code workerId}'s program reports {@code revision}, with plenty of free memory and every model's files. */
    private void reportRevision(
            final WorkerId workerId,
            final @Nullable ConfigurationRevision revision
    ) {
        capacity.reportReading(
                workerId,
                new WorkerReading(PLENTY_OF_MEMORY, Set.of(LLAMA_CPP), revision, UP),
                EVERY_MODELS_FILES,
                NOW
        );
    }

    /** A board not authorized for the profile's engine, or disabled, takes no part of a split. */
    @Test
    void onlyActiveBoardsThatMayRunItsEngineCountForASplit() {
        final var twentyGib = new LocalProfileNeeds(LLAMA_CPP, gib(20));
        refresh(List.of(board1(), worker(BOARD_2, "board-2", ACTIVE, false)), List.of());

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentyGib)).isFalse();
        assertThat(capacity.couldEverHold(twentyGib)).isFalse();

        refresh(List.of(board1(), worker(BOARD_2, "board-2", DISABLED, true)), List.of());

        assertThat(capacity.canPlace(LARGE, LARGE_MODEL, twentyGib)).isFalse();
        assertThat(capacity.couldEverHold(twentyGib)).isFalse();
    }

    /** A profile needing more than the one board has fits nowhere, and no lease's end would help (#405). */
    @Test
    void aProfileNoBoardCanHoldFitsNowhereAndNamesNoLeases() {
        refresh(List.of(board1()), List.of(running(record(1, SMALL, EARLIER, null))));
        capacity.modelInstances().getFirst().attach(lease(SMALL));
        final var twentyGib = new LocalProfileNeeds(LLAMA_CPP, gib(20));

        assertThat(capacity.couldEverHold(twentyGib)).isFalse();
        assertThat(capacity.couldEverHold(TEN_GIB)).isTrue();
        assertThat(capacity.leasesInTheWay(LARGE, LARGE_MODEL, twentyGib)).isEmpty();
    }

    /** An instance on a disabled board takes no new lease, and reconciliation is to take it off the board (#407). */
    @Test
    void anInstanceOnADisabledBoardTakesNoNewLeaseAndIsToLeaveIt() {
        final var instanceRecord = running(record(1, SMALL, EARLIER, null));
        refresh(List.of(board1()), List.of(instanceRecord));
        assertThat(capacity.freeInstanceOf(SMALL, SESSION)).isPresent();
        assertThat(capacity.onDisabledWorkers()).isEmpty();

        refresh(List.of(worker(BOARD_1, "board-1", DISABLED, true)), List.of(instanceRecord));

        assertThat(capacity.freeInstanceOf(SMALL, SESSION)).isEmpty();
        assertThat(capacity.onDisabledWorkers())
                .extracting(LiveModelInstance::id)
                .containsExactly(instanceRecord.id());
    }

    @Test
    void anEndedLeaseFreesItsInstanceAndRecordsItsUse() {
        refresh(
                List.of(worker(BOARD_1, "board-1", ACTIVE, true)),
                List.of(record(1, SMALL, EARLIER, null))
        );
        final var instance = capacity.freeInstanceOf(SMALL, SESSION).orElseThrow();
        instance.attach(lease(SMALL));

        instance.detach(NOW);

        assertThat(instance.isFree()).isTrue();
        assertThat(instance.lastUsedAt()).isEqualTo(NOW);
        assertThat(instance.isIdle()).isTrue();
    }

    /**
     * Refreshes the view from {@code workers} and {@code records}; each worker reads plenty of real free memory, and
     * reports running llama.cpp and holding every profile's model.
     */
    private List<LeaseRecord> refresh(
            final List<Worker> workers,
            final List<ModelInstance> records
    ) {
        workers.forEach(worker -> reportFreeMemory(worker.id(), PLENTY_OF_MEMORY));
        return capacity.refreshFrom(workers, records, capacity.lastChange());
    }

    /**
     * {@code workerId}'s reading: {@code freeMemory} really free, llama.cpp, and every profile's model's files, as its
     * program would report them.
     */
    private void reportFreeMemory(final WorkerId workerId, final FreeMemoryBytes freeMemory) {
        reportFreeMemory(workerId, freeMemory, NOW);
    }

    /** The reading of {@link #reportFreeMemory(WorkerId, FreeMemoryBytes)}, read at {@code readAt}. */
    private void reportFreeMemory(
            final WorkerId workerId,
            final FreeMemoryBytes freeMemory,
            final Instant readAt
    ) {
        capacity.reportReading(
                workerId,
                new WorkerReading(freeMemory, Set.of(LLAMA_CPP), null, UP),
                EVERY_MODELS_FILES,
                readAt
        );
    }

    /** The instance {@code instanceId} served a lease of {@link #SESSION} while running, which ended at {@code endedAt}. */
    private void servedSession(final ModelInstanceId instanceId, final Instant endedAt) {
        final var instance = capacity.modelInstances().stream()
                .filter(liveInstance -> liveInstance.id().equals(instanceId))
                .findFirst()
                .orElseThrow();
        final var endedLease = lease(SMALL, SESSION);
        instance.attach(endedLease);
        instance.detach(endedAt);
        leaseStore.release(endedLease.id());
    }

    /** The worker {@code placement} puts the new instance on, if there's a placement. */
    /**
     * A 20 GiB profile, which no 14 GiB board could ever hold, gets a lease on a new instance split over both boards
     * (D409): the MAIN part on the board with the most free memory, a HELPER on the other.
     */
    @Test
    void aProfileNoBoardCouldHoldIsGrantedASplitOverSeveralBoards() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(12));
        reportFreeMemory(BOARD_2, free(13));

        final var grant = capacity.grant(profileNeeding(gib(20)), SESSION, NOW);

        assertThat(grant).isInstanceOfSatisfying(OnNewSplitInstance.class, split -> {
            assertThat(split.instance().parts())
                    .extracting(ModelInstancePart::workerId, ModelInstancePart::role)
                    .containsExactly(tuple(BOARD_2, MAIN), tuple(BOARD_1, HELPER));
            assertThat(split.instance().isLeasedBy(split.lease().id())).isTrue();
            assertThat(leaseStore.snapshot(split.lease()).state()).isEqualTo(LOADING);
        });
    }

    /**
     * A profile one board could hold is never split, even when no board has room for it now and both together would:
     * its lease is refused, as before.
     */
    @Test
    void aProfileOneBoardCouldHoldIsNeverSplit() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(7));
        reportFreeMemory(BOARD_2, free(7));

        assertThat(capacity.grant(profile(LARGE), SESSION, NOW)).isInstanceOf(Refused.class);
    }

    /** A profile no board could hold, whose split doesn't fit the boards' free memory either, is refused. */
    @Test
    void aSplitThatDoesntFitTheBoardsFreeMemoryIsRefused() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(9));
        reportFreeMemory(BOARD_2, free(9));

        assertThat(capacity.grant(profileNeeding(gib(20)), SESSION, NOW)).isInstanceOf(Refused.class);
    }

    /**
     * A 16 GiB profile no 14 GiB board could hold, with 4 GiB free on each board, gets a split that makes room: the idle
     * 6 GiB instance on each board is marked stopping, with its stop to make room under way.
     */
    @Test
    void aSplitThatMustMakeRoomMarksItsVictimsStopping() {
        final var idleOnBoard1 = running(record(1, SMALL, EARLIER, null));
        final var idleOnBoard2 = onBoard2(running(record(2, SMALL, EARLIER, null)));
        refresh(List.of(board1(), board2()), List.of(idleOnBoard1, idleOnBoard2));
        reportFreeMemory(BOARD_1, free(4));
        reportFreeMemory(BOARD_2, free(4));

        final var grant = capacity.grant(profileNeeding(gib(16)), SESSION, NOW);

        assertThat(grant).isInstanceOfSatisfying(OnNewSplitInstance.class, split -> {
            assertThat(split.victims())
                    .extracting(LiveModelInstance::id)
                    .containsExactlyInAnyOrder(idleOnBoard1.id(), idleOnBoard2.id());
            assertThat(split.victims()).allSatisfy(victim -> assertThat(victim.state()).isEqualTo(STOPPING));
        });
        assertThat(capacity.idsWithOperationUnderWay()).contains(idleOnBoard1.id(), idleOnBoard2.id());
    }

    /**
     * A split whose worker couldn't take its part, with no other board to replace it, fails its lease; its reservation
     * goes, and its victims' stops are no longer under way.
     */
    @Test
    void aSplitWithNoWorkerLeftToReplaceTheOneThatFellShortFailsItsLease() {
        final var idleOnBoard1 = running(record(1, SMALL, EARLIER, null));
        final var idleOnBoard2 = onBoard2(running(record(2, SMALL, EARLIER, null)));
        refresh(List.of(board1(), board2()), List.of(idleOnBoard1, idleOnBoard2));
        reportFreeMemory(BOARD_1, free(4));
        reportFreeMemory(BOARD_2, free(4));
        final var split = (OnNewSplitInstance) capacity.grant(profileNeeding(gib(16)), SESSION, NOW);

        final var relocationResult = capacity.relocateSplit(
                split.instance(),
                split.victims(),
                LARGE,
                HUGE_MODEL,
                new LocalProfileNeeds(LLAMA_CPP, gib(16)),
                ExcludedWorkers.NONE.withEveryPartOf(BOARD_1),
                NOW
        );

        assertThat(relocationResult).isInstanceOf(LeaseFailed.class);
        assertThat(capacity.idsWithOperationUnderWay()).isEmpty();
    }

    /** A split whose lease ended before its worker fell short has nothing to place. */
    /**
     * A profile that a board without its files could hold alone, but no board holding them could, isn't split, nor
     * offered: it waits for a copy of its files, from v0.7 (D420).
     */
    @Test
    void aProfileOnlyABoardWithoutItsFilesCouldHoldAloneWaitsForACopy() {
        final var withoutFiles = worker(BOARD_1, "board-1", gib(14));
        final var smallHolder = worker(BOARD_2, "board-2", gib(10));
        refresh(List.of(withoutFiles, smallHolder), List.of());
        capacity.reportReading(
                BOARD_1,
                new WorkerReading(PLENTY_OF_MEMORY, Set.of(LLAMA_CPP), null, UP),
                new WorkerModelFiles(Map.of()),
                NOW
        );
        final var twelveGib = new LocalProfileNeeds(LLAMA_CPP, gib(12));

        assertThat(capacity.grant(profileNeeding(gib(12)), SESSION, NOW))
                .isInstanceOf(Refused.class);
        assertThat(capacity.canPlace(LARGE, HUGE_MODEL, twelveGib)).isFalse();
        assertThat(capacity.waitsForACopy(LARGE, HUGE_MODEL, twelveGib)).isTrue();
    }

    /**
     * A link_down answer to a start that DECK sent after asking for the kept reading counts until a newer reading. A
     * reading asked for before the answer doesn't undo it, and one asked for after it does (D429).
     */
    @Test
    void aLinkDownAnswerStandsAgainstAnOlderReadingButNotANewerOne(final CapturedOutput output) {
        refresh(List.of(board1()), List.of());
        capacity.reportLinkDown(BOARD_1, NOW.plusSeconds(2));
        reportFreeMemory(BOARD_1, PLENTY_OF_MEMORY, NOW.plusSeconds(1));

        assertThat(output.getOut())
                .containsOnlyOnce("Worker board-1's link is down")
                .doesNotContain("Worker board-1's link is up again");

        reportFreeMemory(BOARD_1, PLENTY_OF_MEMORY, NOW.plusSeconds(3));

        assertThat(output.getOut()).contains("Worker board-1's link is up again");
    }

    /**
     * A second link_down answer for a worker that is already down logs nothing. Neither answer makes the kept report
     * newer, so it still goes once the report retention has passed since the reading (D429).
     */
    @Test
    void aSecondLinkDownAnswerLogsNothingAndTheReportKeepsItsAge(final CapturedOutput output) {
        refresh(List.of(board1()), List.of());
        capacity.reportLinkDown(BOARD_1, NOW.plusSeconds(1));
        capacity.reportLinkDown(BOARD_1, NOW.plusSeconds(2));

        capacity.forgetReading(BOARD_1, NOW.plus(REPORT_RETENTION));

        assertThat(output.getOut()).containsOnlyOnce("Worker board-1's link is down");
        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isFalse();
    }

    /** A link_down answer for a worker with no kept report changes nothing: it counts as down already (D429). */
    @Test
    void aLinkDownAnswerForAWorkerWithNoReportChangesNothing(final CapturedOutput output) {
        capacity.reportLinkDown(BOARD_1, NOW);

        assertThat(output.getOut()).doesNotContain("link is down");
    }

    /**
     * A worker's last report keeps its profiles offered while its readings fail, until the report retention has passed
     * since its last reading that worked; then it goes, so a worker that stays away stops keeping them offered (D419).
     * A reading that works starts the time again.
     */
    @Test
    void aWorkersLastReportGoesOnceItsReadingsHaveFailedForTheRetention() {
        refresh(List.of(board1()), List.of());
        capacity.forgetReading(BOARD_1, NOW.plus(REPORT_RETENTION).minusSeconds(1));
        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isTrue();
        reportFreeMemory(BOARD_1, PLENTY_OF_MEMORY, NOW.plusSeconds(60));
        capacity.forgetReading(BOARD_1, NOW.plus(REPORT_RETENTION));
        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isTrue();

        capacity.forgetReading(BOARD_1, NOW.plusSeconds(60).plus(REPORT_RETENTION));

        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isFalse();
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isFalse();
    }

    /**
     * The report that goes takes the worker's engines with its files: a board that only helped a split, and needs no
     * files for it, stops counting too, so the split it made possible is no longer offered (D421).
     */
    @Test
    void aHelpersLastReportOfItsEnginesGoesWithItsFiles() {
        refresh(List.of(board1(), board2()), List.of());
        final var twentyGib = new LocalProfileNeeds(LLAMA_CPP, gib(20));
        assertThat(capacity.canPlace(LARGE, HUGE_MODEL, twentyGib)).isTrue();

        capacity.forgetReading(BOARD_2, NOW.plus(REPORT_RETENTION));

        assertThat(capacity.hasWorkerHoldingModelFiles(HUGE_MODEL, twentyGib)).isTrue();
        assertThat(capacity.canPlace(LARGE, HUGE_MODEL, twentyGib)).isFalse();
    }

    /**
     * An idle instance on a worker whose last report went, as its readings failed for the report retention, neither
     * keeps its profile offered nor takes a new lease: the worker may be off (D419, D423).
     */
    @Test
    void anInstanceOnAWorkerWhoseReportWentNeitherKeepsItsProfileOfferedNorTakesALease() {
        refresh(List.of(board1()), List.of(running(record(1, SMALL, EARLIER, null))));
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isTrue();
        final var afterTheRetention = NOW.plus(REPORT_RETENTION);

        capacity.forgetReading(BOARD_1, afterTheRetention);

        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isFalse();
        assertThat(capacity.grant(profile(SMALL), SESSION, afterTheRetention))
                .isInstanceOf(Refused.class);
    }

    @Test
    void aSplitWhoseLeaseEndedHasNothingToPlaceAgain() {
        refresh(List.of(board1(), board2()), List.of());
        reportFreeMemory(BOARD_1, free(12));
        reportFreeMemory(BOARD_2, free(13));
        final var split = (OnNewSplitInstance) capacity.grant(profileNeeding(gib(20)), SESSION, NOW);
        capacity.releaseLease(split.lease().id(), NOW);

        final var relocationResult = capacity.relocateSplit(
                split.instance(),
                split.victims(),
                LARGE,
                HUGE_MODEL,
                new LocalProfileNeeds(LLAMA_CPP, gib(20)),
                ExcludedWorkers.NONE.withEveryPartOf(BOARD_1),
                NOW
        );

        assertThat(relocationResult).isInstanceOf(LeaseEnded.class);
    }

    /** A part on a worker DECK doesn't know is a bug: asking for its worker says so. */
    @Test
    void thePartOfAWorkerDeckDoesntKnowHasNoWorker() {
        refresh(List.of(board1()), List.of());
        final var partElsewhere = new ModelInstancePart(BOARD_2, MAIN, gib(6), Share.WHOLE);

        assertThatThrownBy(() -> capacity.workerOf(partElsewhere))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("which DECK doesn't know");
    }

    private static Optional<WorkerId> placedOn(final Optional<ModelInstancePlacement> placement) {
        return placement.map(found -> found.worker().id());
    }

    private static FreeMemoryBytes free(final int gibibytes) {
        return new FreeMemoryBytes((long) gibibytes << 30);
    }

    private static Worker board1() {
        return worker(BOARD_1, "board-1", ACTIVE, true);
    }

    private static Worker board2() {
        return worker(BOARD_2, "board-2", ACTIVE, true);
    }

    private static ModelInstance stopping(final ModelInstance record) {
        return new ModelInstance(
                record.id(),
                record.profileId(),
                STOPPING,
                null,
                record.createdAt(),
                record.lastUsedAt(),
                null,
                record.parts()
        );
    }

    private static ModelInstance onBoard2(final ModelInstance record) {
        final var part = record.parts().getFirst();
        return new ModelInstance(
                record.id(),
                record.profileId(),
                record.state(),
                record.address(),
                record.createdAt(),
                record.lastUsedAt(),
                record.stoppedAt(),
                List.of(
                        new ModelInstancePart(
                                BOARD_2,
                                part.role(),
                                part.memoryBytes(),
                                part.share()
                        )
                )
        );
    }

    private static Worker worker(
            final WorkerId workerId,
            final String name,
            final LifecycleState state,
            final boolean runsLlamaCpp
    ) {
        return worker(workerId, name, gib(14), state, runsLlamaCpp);
    }

    /** An active worker of {@code memory} in all, authorized for llama.cpp. */
    private static Worker worker(
            final WorkerId workerId,
            final String name,
            final MemoryBytes memory
    ) {
        return worker(workerId, name, memory, ACTIVE, true);
    }

    private static Worker worker(
            final WorkerId workerId,
            final String name,
            final MemoryBytes memory,
            final LifecycleState state,
            final boolean runsLlamaCpp
    ) {
        return new Worker(
                workerId,
                new WorkerName(name),
                URI.create("http://192.0.2.11:8083"),
                Path.of("/etc/deck/" + name + ".key"),
                memory,
                state,
                runsLlamaCpp ? Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key")) : Map.of()
        );
    }

    private static ModelInstance record(
            final int number,
            final ModelProfileId profileId,
            final Instant createdAt,
            final @Nullable Instant lastUsedAt
    ) {
        final var memory = profileId.equals(SMALL) ? gib(6) : gib(10);
        return new ModelInstance(
                new ModelInstanceId(
                        UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d0" + number)
                ),
                profileId,
                STARTING,
                null,
                createdAt,
                lastUsedAt,
                null,
                List.of(new ModelInstancePart(BOARD_1, MAIN, memory, Share.WHOLE))
        );
    }

    private static ModelInstance planned(final ModelInstance record) {
        return new ModelInstance(
                record.id(),
                record.profileId(),
                PLANNED,
                null,
                record.createdAt(),
                record.lastUsedAt(),
                null,
                record.parts()
        );
    }

    private static ModelInstance running(final ModelInstance record) {
        return new ModelInstance(
                record.id(),
                record.profileId(),
                RUNNING,
                null,
                record.createdAt(),
                record.lastUsedAt(),
                null,
                record.parts()
        );
    }

    /** A new loading lease on {@code profileId}, of a session of its own: a session holds one live lease on a profile. */
    private LeaseRecord lease(final ModelProfileId profileId) {
        sessionCount++;
        return lease(profileId, new SessionRef("agent-" + sessionCount + "/s-1"));
    }

    private LeaseRecord lease(final ModelProfileId profileId, final SessionRef sessionRef) {
        return leaseStore.register(profile(profileId), sessionRef, LOADING);
    }

    /** A new instance of the small profile, granted to a lease of a session of its own, with its start under way. */
    private LiveModelInstance newInstance() {
        sessionCount++;
        final var sessionRef = new SessionRef("agent-" + sessionCount + "/s-1");
        return ((OnNewInstance) capacity.grant(profile(SMALL), sessionRef, NOW)).instance();
    }

    /** Where {@code instance} is: its worker, with nothing to stop. */
    private ModelInstancePlacement placementOf(final LiveModelInstance instance) {
        return new ModelInstancePlacement(capacity.mainWorkerOf(instance), List.of());
    }

    /** The large profile, needing {@code memory}. */
    private static ModelProfile profileNeeding(final MemoryBytes memory) {
        return new ModelProfile(
                LARGE,
                new ModelName("Qwen4"),
                32768,
                null,
                null,
                new ModelName("qwen4-35b-a3b"),
                new TokenPrices(0, 0, 0),
                new LocalProfileNeeds(LLAMA_CPP, memory)
        );
    }

    /** Profile {@code profileId}: 6 GiB for the small one, 10 GiB for any other. */
    private static ModelProfile profile(final ModelProfileId profileId) {
        return new ModelProfile(
                profileId,
                new ModelName("Qwen3"),
                32768,
                null,
                null,
                new ModelName("qwen3-8b"),
                new TokenPrices(0, 0, 0),
                profileId.equals(SMALL) ? SIX_GIB : TEN_GIB
        );
    }
}
