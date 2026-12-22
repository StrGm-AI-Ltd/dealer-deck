package com.strgmai.deck;

import static java.lang.Thread.State.BLOCKED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/** Checks that a call takes a server's lock itself: while the test holds the lock, the call waits for it. */
public final class LockAssertions {
    /**
     * The longest time that a check waits. So a check that never blocks or never finishes fails, instead of hanging.
     */
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(10);

    private LockAssertions() {}

    /**
     * Asserts that {@code call} waits for {@code lock} while this thread holds it, then finishes once the lock is free,
     * without an exception. {@code name} names the call.
     */
    public static void assertWaitsForTheServersLock(
            final Object lock,
            final String name,
            final Runnable call
    ) throws InterruptedException {
        final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        final var caller = new Thread(call, name);
        caller.setUncaughtExceptionHandler((thread, exception) -> failure.set(exception));
        synchronized (lock) {
            caller.start();
            await().alias(name + " waits for the lock")
                    .atMost(WAIT_LIMIT)
                    .until(() -> caller.getState() == BLOCKED);
        }
        caller.join(WAIT_LIMIT.toMillis());

        assertThat(caller.isAlive()).as(name + " finishes once the lock is free").isFalse();
        assertThat(failure.get()).as(name + " finishes without an exception").isNull();
    }
}
