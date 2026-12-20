package com.strgmai.util;

import static java.lang.System.nanoTime;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import org.jspecify.annotations.Nullable;

/**
 * A stream that's closed once no data has arrived for its idle timeout: a read waiting at that moment, and every read
 * after it, throws an {@link IdleTimeoutException}. It's for a streamed answer: a server that goes silent is noticed,
 * while one that keeps sending may take as long as it needs (#426). The JDK's HTTP client has no timeout between reads,
 * and Spring's read timeout is a deadline on the whole response. Close it to stop its watch.
 *
 * <p>No lock: the reading thread writes {@link #lastDataNanos}, the watchdog reads it, and each field another thread
 * reads is volatile. A check that races with a read at worst waits one more idle timeout.
 */
public final class IdleTimeoutInputStream extends FilterInputStream {
    /** One daemon thread watches every stream: a check compares two times, and at most closes the stream. */
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(watchdogThreads());

    private final Duration idleTimeout;
    /** When data last arrived ({@link System#nanoTime()}): written by the reading thread, read by the watchdog. */
    private volatile long lastDataNanos;
    private volatile boolean timedOut;
    private volatile boolean closed;
    /** Why closing the stream failed when the watchdog closed it, for the next read to report. */
    private volatile @Nullable IOException closeFailure;
    /**
     * Counted down once the watchdog's close of the stream underneath has returned or failed. Closing the stream wakes
     * a read waiting on it, which waits for this before it reports the timeout, so it reports the close's failure too.
     */
    private final CountDownLatch watchdogClose = new CountDownLatch(1);
    private volatile ScheduledFuture<?> nextCheck;

    private static ThreadFactory watchdogThreads() {
        return Thread.ofPlatform()
                .name("idle-timeout-watchdog")
                .daemon()
                .factory();
    }

    public IdleTimeoutInputStream(
            final InputStream in,
            final Duration idleTimeout
    ) {
        super(in);
        this.idleTimeout = idleTimeout;
        this.lastDataNanos = nanoTime();
        this.nextCheck = WATCHDOG.schedule(this::check, idleTimeout.toNanos(), NANOSECONDS);
    }

    @Override
    public int read() throws IOException {
        failIfTimedOut();
        final int value;
        try {
            value = super.read();
        } catch (IOException exception) {
            throw timedOut ? idleTimeoutException(exception) : exception;
        }
        return afterRead(value);
    }

    @Override
    public int read(
            final byte[] buffer,
            final int offset,
            final int length
    ) throws IOException {
        failIfTimedOut();
        final int count;
        try {
            count = super.read(buffer, offset, length);
        } catch (IOException exception) {
            throw timedOut ? idleTimeoutException(exception) : exception;
        }
        return afterRead(count);
    }

    /**
     * Notes that data arrived. A stream the watchdog closed fails, even when closing it made the read end the stream.
     */
    private int afterRead(final int result) throws IOException {
        if (timedOut) {
            throw idleTimeoutException(null);
        }
        if (result > 0) {
            lastDataNanos = nanoTime();
        }
        return result;
    }

    /** A stream the watchdog has closed fails at once, whatever the stream underneath would do. */
    private void failIfTimedOut() throws IdleTimeoutException {
        if (timedOut) {
            throw idleTimeoutException(null);
        }
    }

    private IdleTimeoutException idleTimeoutException(final @Nullable IOException readFailure) {
        awaitTheWatchdogsClose();
        final var exception = new IdleTimeoutException(idleTimeout);
        if (readFailure != null) {
            exception.initCause(readFailure);
        }
        final var failedClose = closeFailure;
        if (failedClose != null) {
            exception.addSuppressed(failedClose);
        }
        return exception;
    }

    /**
     * Waits until the watchdog's close of the stream underneath has returned, at most the idle timeout: a close that
     * takes longer is reported without its outcome.
     */
    private void awaitTheWatchdogsClose() {
        try {
            watchdogClose.await(idleTimeout.toNanos(), NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The watchdog's check: it closes the stream if it has been silent for the idle timeout, or checks again when it would
     * have been.
     */
    private void check() {
        if (closed) {
            return;
        }
        final var silentNanos = nanoTime() - lastDataNanos;
        final var nanosLeft = idleTimeout.toNanos() - silentNanos;
        if (nanosLeft > 0) {
            nextCheck = WATCHDOG.schedule(this::check, nanosLeft, NANOSECONDS);
            return;
        }
        timedOut = true;
        try {
            in.close();
        } catch (IOException exception) {
            // the next read reports it, with the timeout
            closeFailure = exception;
        } finally {
            watchdogClose.countDown();
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        nextCheck.cancel(false);
        super.close();
    }
}
