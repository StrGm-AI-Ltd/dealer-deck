// Allowed: a marker inside a longer name, or after a dot, isn't a marker
class AllowedLongerNameTest {
    @Test
    void theRequestIsBuilt() {
        final var perThread = new ThreadLocal<String>();
        final var direct = MoreExecutors.directExecutor();
        final var request = HttpRequest.newBuilder(uri).timeout(WAIT).build();
    }
}
