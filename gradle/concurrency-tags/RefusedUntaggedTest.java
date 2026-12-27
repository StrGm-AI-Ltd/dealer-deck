// Refused: a test class that waits for another thread, without the tag or a reason
class RefusedUntaggedTest {
    @Test
    void theWorkerCountsDown() throws InterruptedException {
        final var done = new CountDownLatch(1);
        Thread.ofVirtual().start(done::countDown);
        done.await();
    }
}
