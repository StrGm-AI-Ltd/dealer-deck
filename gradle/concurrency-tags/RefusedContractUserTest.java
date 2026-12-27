// Refused: it inherits its tests from AllowedSampleContract, and starts a thread in its own code, without the tag
class RefusedContractUserTest extends AllowedSampleContract {
    @Override
    Repository repository() {
        final var repository = new FakeRepository();
        new Thread(repository::warmUp).start();
        return repository;
    }
}
