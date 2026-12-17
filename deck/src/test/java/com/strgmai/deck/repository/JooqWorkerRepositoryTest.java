package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.WORKER;
import static com.strgmai.deck.jooq.Tables.WORKER_ENGINE;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.WorkerRepository;
import com.strgmai.types.MemoryBytes;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The LOCAL server's workers, as the deployment's migrations insert them, on a real PostgreSQL. */
class JooqWorkerRepositoryTest {
    private static final UUID BOARD_1_ID = UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1");
    private static final UUID BOARD_2_ID = UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2");
    private static final long BOARD_MEMORY = 15_032_385_536L;

    private final WorkerRepository repository = new JooqWorkerRepository(TestDatabase.dslContext());

    @BeforeEach
    void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    @Test
    void thereAreNoWorkersUntilTheDeploymentInsertsThem() {
        assertThat(repository.workers()).isEmpty();
    }

    @Test
    void everyWorkerReadsBackByNameWithItsEngines() {
        insertWorker(BOARD_2_ID, "board-2", "DISABLED");
        insertWorker(BOARD_1_ID, "board-1", "ACTIVE");
        insertEngine(BOARD_1_ID, "LLAMA_CPP");

        assertThat(repository.workers()).containsExactly(
                new Worker(
                        new WorkerId(BOARD_1_ID),
                        new WorkerName("board-1"),
                        URI.create("http://192.0.2.11:8083"),
                        Path.of("/etc/deck/board-1.key"),
                        new MemoryBytes(BOARD_MEMORY),
                        ACTIVE,
                        Map.of(LLAMA_CPP, Path.of("/etc/deck/board-1-llama-cpp.key"))
                ),
                new Worker(
                        new WorkerId(BOARD_2_ID),
                        new WorkerName("board-2"),
                        URI.create("http://192.0.2.11:8083"),
                        Path.of("/etc/deck/board-2.key"),
                        new MemoryBytes(BOARD_MEMORY),
                        DISABLED,
                        Map.of()
                ));
    }

    @Test
    void namesAreUniqueIgnoringCase() {
        insertWorker(BOARD_1_ID, "board-1", "ACTIVE");

        assertThatThrownBy(() -> insertWorker(BOARD_2_ID, "BOARD-1", "ACTIVE"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void aWorkerRunsOnlyEnginesDeckCanDrive() {
        insertWorker(BOARD_1_ID, "board-1", "ACTIVE");

        assertThatThrownBy(() -> insertEngine(BOARD_1_ID, "VLLM"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void aWorkersAddressIsPlainHttpOrHttps() {
        insertWorker(BOARD_1_ID, "board-1", "ACTIVE");
        TestDatabase.dslContext()
                .insertInto(WORKER)
                .set(WORKER.ID, BOARD_2_ID)
                .set(WORKER.NAME, "board-2")
                .set(WORKER.ADDRESS, "https://192.0.2.12:8083")
                .set(WORKER.KEY_REF, "/etc/deck/board-2.key")
                .set(WORKER.MEMORY_BYTES, BOARD_MEMORY)
                .execute();

        assertThat(repository.workers())
                .extracting(Worker::address)
                .containsExactly(URI.create("http://192.0.2.11:8083"), URI.create("https://192.0.2.12:8083"));
    }

    @Test
    void aWorkersAddressIsAUrl() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(WORKER)
                .set(WORKER.NAME, "board-1")
                .set(WORKER.ADDRESS, "192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/board-1.key")
                .set(WORKER.MEMORY_BYTES, BOARD_MEMORY)
                .execute()).isInstanceOf(DataAccessException.class);
    }

    @Test
    void aWorkerHasSomeMemory() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(WORKER)
                .set(WORKER.NAME, "board-1")
                .set(WORKER.ADDRESS, "http://192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/board-1.key")
                .set(WORKER.MEMORY_BYTES, 0L)
                .execute()).isInstanceOf(DataAccessException.class);
    }

    private static void insertWorker(final UUID workerId, final String name, final String state) {
        TestDatabase.dslContext()
                .insertInto(WORKER)
                .set(WORKER.ID, workerId)
                .set(WORKER.NAME, name)
                .set(WORKER.ADDRESS, "http://192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/" + name + ".key")
                .set(WORKER.MEMORY_BYTES, BOARD_MEMORY)
                .set(WORKER.STATE, state)
                .execute();
    }

    private static void insertEngine(final UUID workerId, final String engine) {
        TestDatabase.dslContext()
                .insertInto(WORKER_ENGINE)
                .set(WORKER_ENGINE.WORKER_ID, workerId)
                .set(WORKER_ENGINE.ENGINE, engine)
                .set(WORKER_ENGINE.KEY_REF, "/etc/deck/board-1-llama-cpp.key")
                .execute();
    }
}
