package com.strgmai.deck.service;

import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static java.util.Comparator.comparing;

import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.WorkerRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An in-memory {@link WorkerRepository}, for the services' unit tests. It lists the workers that a test adds, by name,
 * as the database lists them ({@code WorkerRepositoryContract}). The fake is thread-safe.
 */
public class FakeWorkerRepository implements WorkerRepository {
    private final Map<WorkerId, Worker> workersById = new LinkedHashMap<>();

    /** Adds {@code worker}, as a deployment's migration inserts one. */
    public synchronized void add(final Worker worker) {
        workersById.put(worker.id(), worker);
    }

    /** Disables worker {@code workerId}, as an operator's migration does. */
    public synchronized void disable(final WorkerId workerId) {
        workersById.computeIfPresent(workerId, (id, worker) -> new Worker(
                worker.id(),
                worker.name(),
                worker.address(),
                worker.keyFile(),
                worker.memoryBytes(),
                DISABLED,
                worker.inferenceKeyFiles()
        ));
    }

    @Override
    public synchronized List<Worker> workers() {
        return workersById.values().stream()
                .sorted(comparing(worker -> worker.name().value()))
                .toList();
    }
}
