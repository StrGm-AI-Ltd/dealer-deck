package com.strgmai.deck.local.service;

/**
 * Starts the LOCAL server's background work: a model instance's start, or the wait for one, each on a thread of its
 * own. Production starts virtual threads ({@link VirtualLifecycleThreads}). A test can start its own, to keep track of
 * them and wait for them to end (#484).
 */
public interface LifecycleThreads {
    /** Starts {@code work} on a new thread named {@code name}, without waiting for it. */
    void start(String name, Runnable work);
}
