// Refused: the tag on one method leaves the class's other tests out of concurrencyTest
class RefusedTagOnMethodTest {
    @Test
    @Tag("concurrency")
    void theFirstWorkerRuns() {
        Thread.ofVirtual().start(() -> { });
    }

    @Test
    void theSecondWorkerRuns() {
        Thread.ofVirtual().start(() -> { });
    }
}
