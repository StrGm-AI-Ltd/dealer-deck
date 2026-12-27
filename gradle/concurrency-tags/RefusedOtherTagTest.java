// Refused: another tag isn't the concurrency tag
@Tag("slow")
class RefusedOtherTagTest {
    @Test
    void theAnswerTakesItsTime() throws InterruptedException {
        Thread.sleep(100);
    }
}
