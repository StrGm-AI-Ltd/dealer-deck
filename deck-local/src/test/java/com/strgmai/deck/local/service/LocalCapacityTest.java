package com.strgmai.deck.local.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.TokenPrices;
import com.strgmai.worker.api.model.InstanceRole;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Where a new instance goes, which free instance a lease reuses, and what the view keeps when reconciliation refreshes it. */
class LocalCapacityTest {
    private static final long GIB = 1L << 30;
    private static final Instant EARLIER = Instant.parse("2026-12-12T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-12T11:00:00Z");
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    private static final ProfileId SMALL = new ProfileId("boards/qwen3-8b");
    private static final ProfileId LARGE = new ProfileId("boards/qwen3.8-27b");
    private static final LocalProfileNeeds SIX_GIB = new LocalProfileNeeds(Engine.LLAMA_CPP, 6 * GIB);
    private static final LocalProfileNeeds TEN_GIB = new LocalProfileNeeds(Engine.LLAMA_CPP, 10 * GIB);

    private final LocalCapacity capacity = new LocalCapacity();

    @Test
    void aNewInstanceGoesOnTheFirstActiveBoardRunningItsEngineWithRoom() {
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.DISABLED, true), worker(BOARD_2, "board-2", LifecycleState.ACTIVE, true)),
                List.of());

        assertThat(capacity.placementFor(SIX_GIB)).hasValueSatisfying(placement -> {
            assertThat(placement.worker().id()).isEqualTo(BOARD_2);
            assertThat(placement.victims()).isEmpty();
        });
    }

    @Test
    void aBoardWithoutTheEngineOrTooSmallTakesNothing() {
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, false)), List.of());

        assertThat(capacity.placementFor(SIX_GIB)).isEmpty();
        assertThat(capacity.placementFor(new LocalProfileNeeds(Engine.LLAMA_CPP, 20 * GIB))).isEmpty();
    }

    @Test
    void anInstanceWithALeaseKeepsItsMemoryAndIdleOnesAreStoppedTheOneUnusedLongestFirst() {
        final var recentlyUsed = record(1, SMALL, EARLIER, LATER);
        final var unusedLongest = record(2, SMALL, EARLIER, EARLIER);
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(recentlyUsed, unusedLongest));

        // 14 GiB, with two idle 6 GiB instances: one must go for 6 GiB more, and both for 10
        assertThat(capacity.placementFor(SIX_GIB).orElseThrow().victims())
                .extracting(LiveModelInstance::id)
                .containsExactly(unusedLongest.id());
        assertThat(capacity.placementFor(TEN_GIB).orElseThrow().victims())
                .extracting(LiveModelInstance::id)
                .containsExactly(unusedLongest.id(), recentlyUsed.id());

        capacity.freeInstanceOf(SMALL).orElseThrow().attach(lease(SMALL));
        capacity.freeInstanceOf(SMALL).orElseThrow().attach(lease(SMALL));
        assertThat(capacity.placementFor(SIX_GIB)).isEmpty();
        assertThat(capacity.leasesInTheWay(SIX_GIB)).hasSize(2);
    }

    @Test
    void aLeaseReusesTheFreeInstanceOfItsProfileUnusedLongest() {
        final var recentlyUsed = record(1, SMALL, EARLIER, LATER);
        final var unusedLongest = record(2, SMALL, EARLIER, null);
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(recentlyUsed, unusedLongest, record(3, LARGE, EARLIER, null)));

        assertThat(capacity.freeInstanceOf(SMALL)).map(LiveModelInstance::id).contains(unusedLongest.id());
        assertThat(capacity.freeInstanceOf(new ProfileId("boards/other"))).isEmpty();
    }

    @Test
    void aReservationMarksItsVictimsStoppingAndEveryoneBusy() {
        final var idle = record(1, SMALL, EARLIER, null);
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(idle, record(2, SMALL, EARLIER, null)));
        final var placement = capacity.placementFor(TEN_GIB).orElseThrow();
        final var lease = lease(LARGE);

        final var reserved = capacity.reserve(placement, LARGE, 10 * GIB, lease, NOW);

        assertThat(reserved.isBusy()).isTrue();
        assertThat(reserved.lease()).isSameAs(lease);
        assertThat(capacity.instanceLeasedBy(lease.id())).contains(reserved);
        assertThat(placement.victims()).allSatisfy(victim -> {
            assertThat(victim.state()).isEqualTo(ModelInstanceState.STOPPING);
            assertThat(victim.isBusy()).isTrue();
        });
        assertThat(capacity.busyIds()).containsExactlyInAnyOrderElementsOf(placement.victims().stream().map(LiveModelInstance::id).toList());
    }

    @Test
    void aRefreshKeepsWorkUnderWayAndLeasesAndReturnsTheLeasesOfInstancesThatHaveGone() {
        final var kept = record(1, SMALL, EARLIER, null);
        final var gone = record(2, LARGE, EARLIER, null);
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(kept, gone));
        final var keptLease = lease(SMALL);
        final var goneLease = lease(LARGE);
        capacity.freeInstanceOf(SMALL).orElseThrow().attach(keptLease);
        capacity.freeInstanceOf(LARGE).orElseThrow().attach(goneLease);
        final var underWay = capacity.reserve(new Placement(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true), List.of()), SMALL, 6 * GIB, lease(SMALL), NOW);

        final var goneLeases = capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(running(kept)));

        assertThat(goneLeases).containsExactly(goneLease);
        assertThat(capacity.instances()).contains(underWay);
        assertThat(capacity.instanceLeasedBy(keptLease.id())).hasValueSatisfying(instance -> assertThat(instance.state()).isEqualTo(ModelInstanceState.RUNNING));
        assertThat(capacity.isLoaded(SMALL)).isTrue();
        assertThat(capacity.isLoaded(LARGE)).isFalse();
    }

    @Test
    void anInstanceTakesItsRecordsStateOnlyWhenItsFurtherAlong() {
        final var instance = LiveModelInstance.fromRecord(running(record(1, SMALL, EARLIER, null)));

        instance.catchUpWith(ModelInstanceState.STARTING);
        assertThat(instance.state()).isEqualTo(ModelInstanceState.RUNNING);
        instance.catchUpWith(ModelInstanceState.STOPPED);
        assertThat(instance.state()).isEqualTo(ModelInstanceState.STOPPED);
        assertThat(instance.isFree()).isFalse();
        assertThat(instance.isIdle()).isFalse();
    }

    @Test
    void anEndedLeaseFreesItsInstanceAndRecordsItsUse() {
        capacity.replace(List.of(worker(BOARD_1, "board-1", LifecycleState.ACTIVE, true)), List.of(record(1, SMALL, EARLIER, null)));
        final var instance = capacity.freeInstanceOf(SMALL).orElseThrow();
        instance.attach(lease(SMALL));

        instance.detach(NOW);

        assertThat(instance.isFree()).isTrue();
        assertThat(instance.lastUsedAt()).isEqualTo(NOW);
        assertThat(instance.holdsMemory()).isFalse();
    }

    private static Worker worker(
            final WorkerId workerId,
            final String name,
            final LifecycleState state,
            final boolean runsLlamaCpp
    ) {
        return new Worker(workerId, new WorkerName(name), URI.create("http://192.0.2.11:8083"), Path.of("/etc/deck/" + name + ".key"), 14 * GIB, state,
                runsLlamaCpp ? Map.of(Engine.LLAMA_CPP, Path.of("/etc/deck/inference.key")) : Map.of());
    }

    private static ModelInstance record(
            final int number,
            final ProfileId profileId,
            final Instant createdAt,
            final @Nullable Instant lastUsedAt
    ) {
        final var memory = profileId.equals(SMALL) ? 6 * GIB : 10 * GIB;
        return new ModelInstance(new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d0" + number)), profileId, ModelInstanceState.STARTING,
                null, createdAt, lastUsedAt, null, List.of(new ModelInstancePart(BOARD_1, InstanceRole.MAIN, memory, Share.WHOLE)));
    }

    private static ModelInstance running(final ModelInstance record) {
        return new ModelInstance(record.id(), record.profileId(), ModelInstanceState.RUNNING, null, record.createdAt(), record.lastUsedAt(), null,
                record.parts());
    }

    private static LeaseRecord lease(final ProfileId profileId) {
        return new LeaseRecord(new ModelProfile(profileId, new ModelName("Qwen3"), 32768, null, null, new ModelName("qwen3-8b"),
                new TokenPrices(0, 0, 0), new LocalProfileNeeds(Engine.LLAMA_CPP, 6 * GIB)), new SessionRef("agent-a/s-1"), LeaseState.LOADING);
    }
}
