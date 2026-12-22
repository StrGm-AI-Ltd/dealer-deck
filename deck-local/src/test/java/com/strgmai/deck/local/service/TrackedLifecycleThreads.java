package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static java.time.Instant.now;

import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/**
 * The lifecycle's threads in a test: production's virtual threads, each one kept (#484). A test waits for them with
 * {@link #awaitAllEnded}, so no thread outlives its test and prints into a later test's output. A test also waits for
 * them before it checks that a line is absent, or appears only once: by then every line is written.
 * <p>
 * Each thread's work starts after a random delay of a few milliseconds. So the order in which two starts ask for a
 * worker's turn changes from run to run. A test that assumes one order then fails in most runs, not in a few (#439,
 * #481). The delays come from a seed, which each test prints. Setting {@value #SEED_VARIABLE} to that seed repeats the
 * delays, though the threads' own timing can still differ.
 */
final class TrackedLifecycleThreads implements LifecycleThreads {
    /** The longest delay before a thread's work: enough to change which of two starts asks for a turn first. */
    private static final int LONGEST_DELAY_MILLIS = 10;
    /** The environment variable that repeats a test's delays. */
    private static final String SEED_VARIABLE = "DECK_TEST_THREAD_SEED";

    private final LifecycleThreads productionThreads = new VirtualLifecycleThreads();
    private final List<Thread> startedThreads = new CopyOnWriteArrayList<>();
    private final Random delays;

    TrackedLifecycleThreads() {
        final var seed = seed(System.getenv(SEED_VARIABLE));
        delays = new Random(seed);
        // printed before the test's output is captured, so the report of a failed test shows it
        System.out.printf(
                "The start threads' delays come from seed %d: set %s=%d to repeat them%n",
                seed,
                SEED_VARIABLE,
                seed
        );
    }

    @Override
    public Thread startThread(final String threadName, final Runnable work) {
        final var delay = Duration.ofMillis(delays.nextInt(LONGEST_DELAY_MILLIS + 1));
        final var thread = productionThreads.startThread(threadName, () -> {
            ModelInstanceLifecycle.pause(delay);
            work.run();
        });
        startedThreads.add(thread);
        return thread;
    }

    /** The seed that {@code fixedSeed} gives, or a new one when it gives none. */
    private static long seed(final @Nullable String fixedSeed) {
        return fixedSeed == null ? new Random().nextLong() : Long.parseLong(fixedSeed);
    }

    /**
     * Waits until every thread started so far has ended, within {@code bound}, and fails naming any still running. A
     * thread may start another before it ends, so the threads are read again until none is left running.
     */
    void awaitAllEnded(final Duration bound) {
        final var deadline = now().plus(bound);
        try {
            var runningThreads = runningThreads();
            while (!runningThreads.isEmpty()) {
                for (final var thread : runningThreads) {
                    // a duration of zero or less only tests whether the thread has ended
                    if (!thread.join(Duration.between(now(), deadline))) {
                        final var runningThreadNames = runningThreads().stream()
                                .map(Thread::getName)
                                .toList();
                        throw new AssertionError("Threads still running after %s: %s".formatted(
                                bound,
                                runningThreadNames
                        ));
                    }
                }
                runningThreads = runningThreads();
            }
        } catch (final InterruptedException exception) {
            currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the lifecycle's threads", exception);
        }
    }

    private List<Thread> runningThreads() {
        return startedThreads.stream()
                .filter(Thread::isAlive)
                .toList();
    }
}
