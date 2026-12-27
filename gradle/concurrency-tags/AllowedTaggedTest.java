// Allowed: the same test class, with the tag
@Tag("concurrency")
class AllowedTaggedTest {
    @Test
    void theWorkerCountsDown() throws InterruptedException {
        final var done = new CountDownLatch(1);
        Thread.ofVirtual().start(done::countDown);
        done.await();
    }
}
