// Allowed: a helper that starts threads, but has no test method of its own
class AllowedHelper {
    Thread startWorker(final Runnable work) {
        return new Thread(work);
    }
}
