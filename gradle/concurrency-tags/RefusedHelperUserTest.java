// Refused: a test class that starts a thread through a helper, AllowedHelper, without the tag
class RefusedHelperUserTest {
    @Test
    void theWorkerRuns() {
        new AllowedHelper().startWorker(() -> { });
    }
}
