package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The rules that choose workers for a lease, on snapshots built here: {@code LocalCapacityTest} covers them through the
 * view that takes the snapshots.
 */
class WorkerChoiceTest {
    private static final Instant EARLIER = Instant.parse("2026-12-12T10:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-12T11:00:00Z");
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    private static final ModelProfileId LARGE = new ModelProfileId("boards/qwen3.8-27b");
    private static final LocalProfileNeeds TEN_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(10));
    private static final Worker BOARD = new Worker(
            BOARD_1,
            new WorkerName("board-1"),
            URI.create("http://192.0.2.11:8083"),
            Path.of("/etc/deck/board-1.key"),
            gib(14),
            ACTIVE,
            Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key"))
    );

    /** The snapshot is the choice's own: what it was taken from may change afterwards without changing the choice. */
    @Test
    void aSnapshotIsUnchangedByLaterChangesToWhatItWasTakenFrom() {
        final List<Worker> workers = new ArrayList<>(List.of(BOARD));
        final Map<WorkerId, FreeMemoryBytes> readings = new HashMap<>(
                Map.of(BOARD_1, new FreeMemoryBytes(gib(14).value()))
        );
        final Set<ModelProfileId> refusedByBoard = new HashSet<>();
        final Map<WorkerId, Set<ModelProfileId>> refusedProfiles = new HashMap<>(Map.of(BOARD_1, refusedByBoard));
        final var choice = new WorkerChoice(workers, List.of(), readings, refusedProfiles);

        workers.clear();
        readings.clear();
        refusedByBoard.add(LARGE);

        assertThat(choice.placementFor(LARGE, TEN_GIB, Set.of()))
                .hasValueSatisfying(chosen -> assertThat(chosen.worker()).isEqualTo(BOARD));
    }

    /**
     * A board with 14 GiB that holds two 6 GiB instances, one idle and one leased. 8 GiB more: stopping the idle one is
     * enough. 14 GiB: it isn't, and the leased one's lease is the one in the way. The idle one is free for a new lease.
     */
    @Test
    void anIdleInstanceIsStoppedForRoomAndALeasedOneIsInTheWay() {
        final var idle = facts(1, null, EARLIER);
        final var leased = facts(2, new LeaseId("lease-held"), LATER);
        final var choice = new WorkerChoice(
                List.of(BOARD),
                List.of(idle, leased),
                Map.of(BOARD_1, new FreeMemoryBytes(gib(2).value())),
                Map.of()
        );
        final var eightGib = new LocalProfileNeeds(LLAMA_CPP, gib(8));
        final var fourteenGib = new LocalProfileNeeds(LLAMA_CPP, gib(14));

        assertThat(choice.placementFor(LARGE, eightGib, Set.of()))
                .hasValueSatisfying(chosen -> assertThat(chosen.victimIds()).containsExactly(idle.id()));
        assertThat(choice.leasesInTheWay(LARGE, eightGib)).isEmpty();
        assertThat(choice.placementFor(LARGE, fourteenGib, Set.of())).isEmpty();
        assertThat(choice.leasesInTheWay(LARGE, fourteenGib)).containsExactly(new LeaseId("lease-held"));
        assertThat(choice.freeInstanceOf(SMALL, new SessionRef("agent-a/s-1"))).contains(idle.id());
    }

    /** A running 6 GiB instance of the small profile on board 1, serving {@code leaseId} if given, last used then. */
    private static InstanceFacts facts(
            final int number,
            final @Nullable LeaseId leaseId,
            final Instant lastUsedAt
    ) {
        return new InstanceFacts(
                new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d0" + number)),
                SMALL,
                List.of(new ModelInstancePart(BOARD_1, MAIN, gib(6), Share.WHOLE)),
                RUNNING,
                leaseId == null,
                leaseId == null,
                false,
                leaseId,
                lastUsedAt,
                null
        );
    }
}
