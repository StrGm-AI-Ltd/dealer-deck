package com.strgmai.deck.repository;

import com.strgmai.deck.service.FakeModelInstanceRepository;
import com.strgmai.deck.service.ModelInstanceRepository;

/** The services' fake keeps the database's rules for model instances. */
class FakeModelInstanceRepositoryContractTest extends ModelInstanceRepositoryContract {
    private final FakeModelInstanceRepository repository = new FakeModelInstanceRepository();

    @Override
    ModelInstanceRepository repository() {
        return repository;
    }
}
