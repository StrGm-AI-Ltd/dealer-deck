package com.strgmai.deck.repository;

/** The services' fake keeps the database's rules for model instances. */
class FakeModelInstanceRepositoryContractTest extends ModelInstanceRepositoryContract {
    private final FakeModelInstanceRepository repository = new FakeModelInstanceRepository();

    @Override
    ModelInstanceRepository repository() {
        return repository;
    }
}
