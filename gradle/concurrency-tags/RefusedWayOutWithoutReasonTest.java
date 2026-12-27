// Not a concurrency test:
// Refused: the line above gives no reason, so it isn't the way out
class RefusedWayOutWithoutReasonTest {
    @Test
    void theWorkerCountsDown() {
        final var done = new CountDownLatch(1);
    }
}
