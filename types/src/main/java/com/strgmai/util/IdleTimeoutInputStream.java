package com.strgmai.util;

import static java.lang.System.nanoTime;
import static java.lang.Thread.currentThread;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

/**
 * A stream that's closed once no data has arrived for its idle timeout: a read waiting at that moment, and every read
 * after it, throws an {@link IdleTimeoutException}. It's for a streamed answer: a server that goes silent is noticed,
 * while one that keeps sending may take as long as it needs (#426). The JDK's HTTP client has no timeout between reads,
 * and Spring's read timeout is a deadline on the whole response. Close it to stop its watch.
 *
 * <p>No lock: the reading thread writes {@link #lastDataNanos}, the watchdog reads it, and each field another thread
 * reads is volatile. A check that races with a read at worst waits one more idle timeout. A read that reports the
 * timeout first waits, up to {@link #closeWait}, for {@link #watchdogCloseOutcome}: why the watchdog's close failed.
 */
public final class IdleTimeoutInputStream extends FilterInputStream {
    /**
     * The most a read waits for the watchdog's close, however long the idle timeout: DECK then reports its cause well
     * inside the minute between its idle timeout and DEALER's (D406).
     */
    private static final Duration MAX_CLOSE_WAIT = Duration.ofSeconds(5);
    /** One daemon thread watches every stream: a check compares two times, and at most closes the stream. */
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(watchdogThreads());

    private final Duration idleTimeout;
    /**
     * How long a read waits for the watchdog's close: the idle timeout, or {@link #MAX_CLOSE_WAIT} if that's shorter.
     */
    private final Duration closeWait;
    /** When data last arrived ({@link System#nanoTime()}): written by the reading thread, read by the watchdog. */
    private volatile long lastDataNanos;
    private volatile boolean timedOut;
    private volatile boolean closed;
    /**
     * How the watchdog's close of the stream underneath ended: completed once it returned, or exceptionally with the
     * {@link IOException} it threw. Closing the stream wakes a read waiting on it, which waits for this before it
     * reports the timeout, so it reports the close's failure too.
     */
    private final CompletableFuture<@Nullable Void> watchdogCloseOutcome = new CompletableFuture<>();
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
        this.closeWait = closeWaitFor(idleTimeout);
        this.lastDataNanos = nanoTime();
        this.nextCheck = WATCHDOG.schedule(this::check, idleTimeout.toNanos(), NANOSECONDS);
    }

    /** How long a read waits for the watchdog's close: {@code idleTimeout}, or {@link #MAX_CLOSE_WAIT} if shorter. */
    static Duration closeWaitFor(final Duration idleTimeout) {
        return idleTimeout.compareTo(MAX_CLOSE_WAIT) < 0 ? idleTimeout : MAX_CLOSE_WAIT;
    }

    @Override
    public int read() throws IOException {
        failIfTimedOut();
        final int value;
        try {
            value = super.read();
        } catch (IOException exception) {
            throw timedOut ? idleTimeoutExceptionOnceClosed(exception) : exception;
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
            throw timedOut ? idleTimeoutExceptionOnceClosed(exception) : exception;
        }
        return afterRead(count);
    }

    /**
     * Notes that data arrived. A stream the watchdog closed fails, even when closing it made the read end the stream.
     */
    private int afterRead(final int result) throws IOException {
        if (timedOut) {
            throw idleTimeoutExceptionOnceClosed(null);
        }
        if (result > 0) {
            lastDataNanos = nanoTime();
        }
        return result;
    }

    /**
     * A stream the watchdog has closed fails without reading the stream underneath, whatever that would do: once the
     * watchdog's close has ended, or after {@link #closeWait}.
     */
    private void failIfTimedOut() throws IdleTimeoutException {
        if (timedOut) {
            throw idleTimeoutExceptionOnceClosed(null);
        }
    }

    /**
     * The timeout, built once the watchdog's close of the stream underneath has ended. It waits up to
     * {@link #closeWait}, and carries the close's failure, or a note that the close hadn't ended.
     */
    private IdleTimeoutException idleTimeoutExceptionOnceClosed(final @Nullable IOException readFailure) {
        final var exception = new IdleTimeoutException(idleTimeout);
        if (readFailure != null) {
            exception.initCause(readFailure);
        }
        final var closeFailure = watchdogCloseFailure();
        if (closeFailure != null) {
            exception.addSuppressed(closeFailure);
        }
        return exception;
    }

    /**
     * Why the watchdog's close failed, a note if it hadn't ended within {@link #closeWait}, or null if it returned. A
     * read on an interrupted thread doesn't wait, and stays interrupted.
     */
    private @Nullable IOException watchdogCloseFailure() {
        try {
            watchdogCloseOutcome.get(closeWait.toNanos(), NANOSECONDS);
            return null;
        } catch (ExecutionException exception) {
            // the watchdog completes it exceptionally only with the IOException its close threw
            return (IOException) exception.getCause();
        } catch (TimeoutException exception) {
            return new IOException("Closing the stream underneath hadn't ended after %s".formatted(closeWait));
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            return null;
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
            // the read that reports the timeout reports it too
            watchdogCloseOutcome.completeExceptionally(exception);
        } finally {
            // a close that returned, or threw something else, has no failure to report; a completed outcome stays
            watchdogCloseOutcome.complete(null);
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        nextCheck.cancel(false);
        super.close();
    }
}
