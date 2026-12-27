package com.strgmai.deck.local.service;

import static java.lang.Thread.State.TIMED_WAITING;
import static java.lang.Thread.currentThread;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("concurrency")
class TrackedLifecycleThreadsTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    /** A bound that a thread waiting for its release outlasts, so the wait fails. */
    private static final Duration SHORT_BOUND = Duration.ofSeconds(2);

    private final TrackedLifecycleThreads lifecycleThreads = new TrackedLifecycleThreads();

    /**
     * The first thread starts the second only once the test's thread is waiting for the first. So the second wasn't
     * there when the wait first read the threads. The wait still finds it, and fails while it runs.
     */
    @Test
    void findsAThreadThatAnotherStartedWhileTheWaitWasUnderWay() {
        final var testThread = currentThread();
        final var childThreadMayEnd = new CountDownLatch(1);
        lifecycleThreads.startThread("start-lease-1", () -> {
            await().atMost(WAIT).until(() -> testThread.getState() == TIMED_WAITING);
            lifecycleThreads.startThread("await-lease-1", () -> awaitRelease(childThreadMayEnd));
        });

        assertThatThrownBy(() -> lifecycleThreads.awaitAllEnded(SHORT_BOUND))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("await-lease-1");

        childThreadMayEnd.countDown();
        lifecycleThreads.awaitAllEnded(WAIT);
    }

    @Test
    void failsNamingAThreadStillRunningAtTheBound() {
        final var threadMayEnd = new CountDownLatch(1);
        lifecycleThreads.startThread("start-lease-2", () -> awaitRelease(threadMayEnd));

        assertThatThrownBy(() -> lifecycleThreads.awaitAllEnded(Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("start-lease-2");

        threadMayEnd.countDown();
        lifecycleThreads.awaitAllEnded(WAIT);
    }

    /** A seed set in the environment repeats a run's delays; text that isn't a whole number names the variable. */
    @Test
    void aSeedComesFromItsTextOrIsNew() {
        assertThat(TrackedLifecycleThreads.seedFrom("42")).isEqualTo(42L);
        assertThat(TrackedLifecycleThreads.seedFrom("-7")).isEqualTo(-7L);
        assertThatThrownBy(() -> TrackedLifecycleThreads.seedFrom("forty-two"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("DECK_TEST_THREAD_SEED must be a whole number, not forty-two");
        // a new seed each time: two equal ones in a row would be a chance of 1 in 2^64
        assertThat(TrackedLifecycleThreads.seedFrom(null))
                .isNotEqualTo(TrackedLifecycleThreads.seedFrom(null));
    }

    /** Waits until {@code release} is counted down; the timeout only bounds the thread's life. */
    private static void awaitRelease(final CountDownLatch release) {
        try {
            release.await(WAIT.toMillis(), MILLISECONDS);
        } catch (final InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
