package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.WORKER;
import static com.strgmai.deck.jooq.Tables.WORKER_ENGINE;
import static java.util.stream.Collectors.toMap;

import com.strgmai.deck.jooq.tables.records.WorkerEngineRecord;
import com.strgmai.deck.jooq.tables.records.WorkerRecord;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

/** The LOCAL server's workers and the engines each runs, which the deployment's own migrations insert. */
@Repository
public class WorkerRepository {
    private static final Logger log = LoggerFactory.getLogger(WorkerRepository.class);

    private final DSLContext dslContext;

    public WorkerRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /**
     * Every worker, active or disabled, by name, with its engines: DECK asks each one's program what it runs, and stops
     * what it doesn't know, on a disabled worker too.
     */
    public List<Worker> workers() {
        final var enginesByWorker = dslContext.selectFrom(WORKER_ENGINE)
                .fetchGroups(WORKER_ENGINE.WORKER_ID, engineRecord -> engineRecord);
        final var workers = dslContext.selectFrom(WORKER)
                .orderBy(WORKER.NAME)
                .fetch(workerRecord -> worker(workerRecord, enginesByWorker.getOrDefault(workerRecord.getId(), List.of())));
        log.debug("Read {} workers", workers.size());
        return workers;
    }

    private static Worker worker(
            final WorkerRecord workerRecord,
            final List<WorkerEngineRecord> engineRecords
    ) {
        final var inferenceKeyFiles = engineRecords.stream()
                .collect(toMap(engineRecord -> Engine.valueOf(engineRecord.getEngine()), engineRecord -> Path.of(engineRecord.getKeyRef())));
        return new Worker(new WorkerId(workerRecord.getId()), new WorkerName(workerRecord.getName()), URI.create(workerRecord.getAddress()),
                Path.of(workerRecord.getKeyRef()), workerRecord.getMemoryBytes(), LifecycleState.valueOf(workerRecord.getState()), inferenceKeyFiles);
    }
}
