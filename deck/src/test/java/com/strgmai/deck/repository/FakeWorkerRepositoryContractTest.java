package com.strgmai.deck.repository;

import com.strgmai.deck.model.Worker;
import com.strgmai.deck.service.FakeWorkerRepository;
import com.strgmai.deck.service.WorkerRepository;

/** The services' fake lists workers as the database does. */
class FakeWorkerRepositoryContractTest extends WorkerRepositoryContract {
    private final FakeWorkerRepository repository = new FakeWorkerRepository();

    @Override
    WorkerRepository repository() {
        return repository;
    }

    @Override
    void add(final Worker worker) {
        repository.add(worker);
    }
}
