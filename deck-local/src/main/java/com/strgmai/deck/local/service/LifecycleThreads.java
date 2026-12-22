package com.strgmai.deck.local.service;

/**
 * Starts the LOCAL server's background work: a model instance's start, or the wait for one, each on a thread of its
 * own. Production starts virtual threads ({@link VirtualLifecycleThreads}). A test can wrap production's threads, to
 * keep track of them and wait for them to end (#484).
 */
public interface LifecycleThreads {
    /**
     * Starts {@code work} on a new thread named {@code threadName}, without waiting for it, and returns the thread. The
     * thread has ended once an exception that ended it has been handled, so a caller that joins it sees what the
     * handler logged.
     */
    Thread startThread(String threadName, Runnable work);
}
