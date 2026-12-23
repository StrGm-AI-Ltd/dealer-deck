package com.strgmai.deck.local.service;

import static java.lang.Long.parseLong;
import static java.lang.System.getenv;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;

import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The lifecycle's threads in a test: production's virtual threads, each one kept (#484). A test class registers it as
 * an extension (with {@code @RegisterExtension}), and after each test it waits for the test's threads to end. So no
 * thread outlives its test and prints into a later test's output. A test also calls {@link #awaitAllEnded} before it
 * checks that a line is absent or appears only once. By then every line is written.
 * <p>
 * Each thread's work starts after a random delay of a few milliseconds. So the order in which two starts ask for a
 * worker's turn changes from run to run. A test that assumes one order then fails in about half the runs, where before
 * it failed in almost none (#439, #481). The delays come from a seed, which a failed test logs. Setting
 * {@value #SEED_VARIABLE} to that seed, and running the tests again with {@code --rerun}, repeats the delays, though
 * the threads' own timing can still differ.
 */
final class TrackedLifecycleThreads implements LifecycleThreads, AfterEachCallback, TestWatcher {
    private static final Logger log = LoggerFactory.getLogger(TrackedLifecycleThreads.class);
    /** The longest delay before a thread's work: enough to change which of two starts asks for a turn first. */
    private static final Duration LONGEST_DELAY = Duration.ofMillis(10);
    /** How long a test's threads have to end once the test is over. */
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** The environment variable that repeats a test's delays. */
    private static final String SEED_VARIABLE = "DECK_TEST_THREAD_SEED";

    private final LifecycleThreads productionLifecycleThreads = new VirtualLifecycleThreads();
    private final List<Thread> startedThreads = new CopyOnWriteArrayList<>();
    private final long seed = seedFrom(getenv(SEED_VARIABLE));
    private final Random delayRandom = new Random(seed);

    @Override
    public Thread startThread(final String threadName, final Runnable work) {
        final var delay = Duration.ofMillis(delayRandom.nextLong(LONGEST_DELAY.toMillis() + 1));
        final var thread = productionLifecycleThreads.startThread(threadName, () -> {
            ModelInstanceLifecycle.pause(delay);
            work.run();
        });
        startedThreads.add(thread);
        return thread;
    }

    @Override
    public void afterEach(final ExtensionContext context) {
        awaitAllEnded(WAIT);
    }

    @Override
    public void testFailed(final ExtensionContext context, final @Nullable Throwable cause) {
        log.error(
                "Test {} failed with the start threads' delays from seed {}: to repeat them, set {}={} and run the "
                        + "tests again with --rerun",
                context.getDisplayName(),
                seed,
                SEED_VARIABLE,
                seed
        );
    }

    /** The seed that {@code seedText} gives, or a new one when it gives none. */
    static long seedFrom(final @Nullable String seedText) {
        if (seedText == null) {
            return new Random().nextLong();
        }
        try {
            return parseLong(seedText);
        } catch (final NumberFormatException exception) {
            throw new IllegalArgumentException(
                    "%s must be a whole number, not %s".formatted(SEED_VARIABLE, seedText),
                    exception
            );
        }
    }

    /**
     * Waits until every thread started so far has ended, within {@code bound}, and fails naming any still running. A
     * thread may start another before it ends, so the threads are read again until none is left running.
     */
    void awaitAllEnded(final Duration bound) {
        final var deadline = now().plus(bound);
        try {
            var runningThreads = threadsStillRunning();
            while (!runningThreads.isEmpty()) {
                for (final var thread : runningThreads) {
                    // a duration of zero or less only tests whether the thread has ended
                    if (!thread.join(Duration.between(now(), deadline))) {
                        final var runningThreadNames = threadsStillRunning().stream()
                                .map(Thread::getName)
                                .toList();
                        throw new AssertionError("Threads still running after %s: %s".formatted(
                                bound,
                                runningThreadNames
                        ));
                    }
                }
                runningThreads = threadsStillRunning();
            }
        } catch (final InterruptedException exception) {
            currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the lifecycle's threads", exception);
        }
    }

    private List<Thread> threadsStillRunning() {
        return startedThreads.stream()
                .filter(Thread::isAlive)
                .toList();
    }
}
