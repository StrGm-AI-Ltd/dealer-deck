package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.WORKER;
import static com.strgmai.deck.jooq.Tables.WORKER_ENGINE;

import com.strgmai.deck.model.Worker;
import com.strgmai.deck.service.WorkerRepository;
import org.junit.jupiter.api.BeforeEach;

/** The database's repository lists workers as the services' fake does. */
class JooqWorkerRepositoryContractTest extends WorkerRepositoryContract {
    private final WorkerRepository repository = new JooqWorkerRepository(TestDatabase.dslContext());

    @BeforeEach
    void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    @Override
    WorkerRepository repository() {
        return repository;
    }

    @Override
    void add(final Worker worker) {
        final var dslContext = TestDatabase.dslContext();
        dslContext.insertInto(WORKER)
                .set(WORKER.ID, worker.id().value())
                .set(WORKER.NAME, worker.name().value())
                .set(WORKER.ADDRESS, worker.address().toString())
                .set(WORKER.KEY_REF, worker.keyFile().toString())
                .set(WORKER.MEMORY_BYTES, worker.memoryBytes().value())
                .set(WORKER.STATE, worker.state().name())
                .execute();
        worker.inferenceKeyFiles().forEach((engine, keyFile) -> dslContext.insertInto(WORKER_ENGINE)
                .set(WORKER_ENGINE.WORKER_ID, worker.id().value())
                .set(WORKER_ENGINE.ENGINE, engine.name())
                .set(WORKER_ENGINE.KEY_REF, keyFile.toString())
                .execute());
    }
}
