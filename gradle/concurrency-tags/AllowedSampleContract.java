// Allowed: a test class whose tests hold no marker; RefusedContractUserTest inherits its tests
abstract class AllowedSampleContract {
    @Test
    void theRepositoryKeepsWhatItSaves() {
        repository().save("lease-1");
    }

    abstract Repository repository();
}
