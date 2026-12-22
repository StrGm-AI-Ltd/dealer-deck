package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The lifecycle's threads in a test: production's virtual threads, each kept until it has ended (#484). A test waits
 * for them with {@link #awaitAllEnded}, so no thread outlives its test and prints into a later test's output. A test
 * also waits for them before it checks that a line is absent, or appears only once: by then every line is written.
 */
final class TrackedLifecycleThreads implements LifecycleThreads {
    private final LifecycleThreads production = new VirtualLifecycleThreads();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();

    @Override
    public Thread startThread(final String threadName, final Runnable work) {
        final var thread = production.startThread(threadName, work);
        threads.add(thread);
        return thread;
    }

    /**
     * Waits until every thread started so far has ended, within {@code bound}, and fails naming any still running. A
     * thread may start another before it ends, so the threads are read again until none is left running.
     */
    void awaitAllEnded(final Duration bound) {
        final var deadline = Instant.now().plus(bound);
        try {
            while (true) {
                final var running = threads.stream().filter(Thread::isAlive).toList();
                if (running.isEmpty()) {
                    return;
                }
                for (final var thread : running) {
                    final var left = Duration.between(Instant.now(), deadline);
                    if (left.isNegative() || !thread.join(left)) {
                        throw new AssertionError("Threads still running after %s: %s".formatted(
                                bound,
                                threads.stream().filter(Thread::isAlive).map(Thread::getName).toList()
                        ));
                    }
                }
            }
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the lifecycle's threads", exception);
        }
    }
}
