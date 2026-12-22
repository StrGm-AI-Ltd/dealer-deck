package com.strgmai.deck.repository;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.WorkerRepository;
import com.strgmai.types.MemoryBytes;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * What every {@link WorkerRepository} does, the database's and the services' fake alike. The LOCAL server places by the
 * repository's order.
 */
abstract class WorkerRepositoryContract {
    private static final MemoryBytes BOARD_MEMORY = gib(14);

    /** The repository under test, with no workers. */
    abstract WorkerRepository repository();

    /** Adds {@code worker}, as a deployment's migration does. */
    abstract void add(Worker worker);

    @Test
    void everyWorkerIsListedByNameWithItsStateAndEngines() {
        final var board2 = new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2")),
                new WorkerName("board-2"),
                URI.create("http://192.0.2.12:8083"),
                Path.of("/etc/deck/board-2.key"),
                BOARD_MEMORY,
                DISABLED,
                Map.of()
        );
        final var board1 = new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")),
                new WorkerName("board-1"),
                URI.create("http://192.0.2.11:8083"),
                Path.of("/etc/deck/board-1.key"),
                BOARD_MEMORY,
                ACTIVE,
                Map.of(LLAMA_CPP, Path.of("/etc/deck/board-1-llama-cpp.key"))
        );

        add(board2);
        add(board1);

        assertThat(repository().workers()).containsExactly(board1, board2);
    }
}
