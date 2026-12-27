// Not a concurrency test: the executor runs each task on the calling thread
// Allowed: a test class with a marker and its reason
class AllowedWithReasonTest {
    private final ExecutorService executor = new DirectExecutorService();

    @Test
    void theTaskRuns() {
        executor.execute(() -> { });
    }
}
