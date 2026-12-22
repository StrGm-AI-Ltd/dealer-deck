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
 * A stream that's closed once no data has arrived for its idle timeout. Then a read that's waiting at that moment
 * throws an {@link IdleTimeoutException}, and so does every later read.
 *
 * <p>The stream is for a streamed answer. A server that goes silent is noticed, but a server that keeps sending may
 * take as long as it needs (#426). The JDK's HTTP client has no timeout between reads, and Spring's read timeout is a
 * deadline on the whole response. Close the stream to stop its watch.
 *
 * <p>The class uses no lock. The reading thread writes {@link #lastDataNanos}, and the watchdog reads it. Each field
 * that another thread reads is volatile. If a check races with a read, the check waits at most one more idle timeout.
 *
 * <p>Before a read reports the timeout, it waits for {@link #watchdogCloseOutcome}, which tells why the watchdog's
 * close failed. The read waits up to {@link #closeWait}.
 */
public final class IdleTimeoutInputStream extends FilterInputStream {
    /**
     * The most that a read waits for the watchdog's close, however long the idle timeout is. So DECK reports the
     * timeout's cause well inside the minute between DECK's idle timeout and DEALER's (D406).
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
     * How the watchdog's close of the stream underneath ended. The outcome is completed once the close returned, or
     * completed exceptionally with the {@link IOException} that the close threw. Closing the stream wakes a read that's
     * waiting on the stream. That read waits for this outcome before it reports the timeout, so the read reports the
     * close's failure too.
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
     * Notes that data arrived. A stream that the watchdog closed fails, even when the close made the read end the
     * stream.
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
     * A stream that the watchdog has closed fails without reading the stream underneath, whatever the stream underneath
     * would do. It fails once the watchdog's close has ended, or after {@link #closeWait}.
     */
    private void failIfTimedOut() throws IdleTimeoutException {
        if (timedOut) {
            throw idleTimeoutExceptionOnceClosed(null);
        }
    }

    /**
     * The timeout, built once the watchdog's close of the stream underneath has ended. The method waits up to
     * {@link #closeWait}. The timeout carries the close's failure, or a note that the close hadn't ended.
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
     * Why the watchdog's close failed. The result is a note if the close hadn't ended within {@link #closeWait}, or
     * null if the close returned. A read on an interrupted thread doesn't wait, and the thread stays interrupted.
     */
    private @Nullable IOException watchdogCloseFailure() {
        try {
            watchdogCloseOutcome.get(closeWait.toNanos(), NANOSECONDS);
            return null;
        } catch (ExecutionException exception) {
            // the watchdog completes the outcome exceptionally only with the IOException that its close threw
            return (IOException) exception.getCause();
        } catch (TimeoutException exception) {
            return new IOException("Closing the stream underneath hadn't ended after %s".formatted(closeWait));
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            return null;
        }
    }

    /**
     * The watchdog's check. If the stream has been silent for the idle timeout, the check closes the stream. Otherwise,
     * the check runs again when the stream would have been silent for the idle timeout.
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
            // the read that reports the timeout reports this failure too
            watchdogCloseOutcome.completeExceptionally(exception);
        } finally {
            // a close that returned, or threw something else, has no failure to report. An outcome that's already
            // completed stays as it is.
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
