// Allowed: a marker only in a comment, such as CountDownLatch or Thread.sleep(100), doesn't count
class AllowedCommentMentionTest {
    /** Unlike a test with a CountDownLatch, this one runs on the test's own thread. */
    @Test
    void theCountIsKept() {
        counter.add(1);
    }
}
