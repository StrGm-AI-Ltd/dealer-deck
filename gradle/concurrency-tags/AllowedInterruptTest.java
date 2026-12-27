// Allowed: a test that interrupts its own thread needs no timing, so an interrupt isn't a marker
class AllowedInterruptTest {
    @Test
    void anInterruptedCallStops() {
        currentThread().interrupt();
    }
}
