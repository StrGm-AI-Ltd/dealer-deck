package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TrackedLifecycleThreadsTest {
    private static final Duration WAIT = Duration.ofSeconds(10);

    private final TrackedLifecycleThreads lifecycleThreads = new TrackedLifecycleThreads();

    @Test
    void waitsForAThreadThatAnotherStartedBeforeItEnded() {
        final var childMayEnd = new CountDownLatch(1);
        final var child = new AtomicReference<Thread>();
        lifecycleThreads.startThread("start-lease-1", () -> child.set(lifecycleThreads.startThread(
                "await-lease-1",
                () -> awaitQuietly(childMayEnd)
        )));
        childMayEnd.countDown();

        lifecycleThreads.awaitAllEnded(WAIT);

        assertThat(child.get()).isNotNull().satisfies(thread -> assertThat(thread.isAlive()).isFalse());
    }

    @Test
    void failsNamingAThreadStillRunningAtTheBound() {
        final var mayEnd = new CountDownLatch(1);
        lifecycleThreads.startThread("start-lease-2", () -> awaitQuietly(mayEnd));

        assertThatThrownBy(() -> lifecycleThreads.awaitAllEnded(Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("start-lease-2");

        mayEnd.countDown();
        lifecycleThreads.awaitAllEnded(WAIT);
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            assertThat(latch.await(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
