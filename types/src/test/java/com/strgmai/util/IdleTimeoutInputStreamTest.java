package com.strgmai.util;

import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A streamed answer that keeps sending may take as long as it needs. A streamed answer that goes silent is cut off
 * (#426).
 */
@Tag("concurrency")
class IdleTimeoutInputStreamTest {
    private static final Duration IDLE_TIMEOUT = Duration.ofMillis(300);
    /** Shorter than the idle timeout: the gap between chunks of a server that keeps sending. */
    private static final long SHORT_GAP_MILLIS = 100;
    /**
     * How long a failing close waits before it throws, once it has woken the read. The delay is long enough for the
     * read to win the race without the fix. It's also shorter than the read's wait for the close, which is the idle
     * timeout here.
     */
    private static final Duration CLOSE_FAILURE_DELAY = Duration.ofMillis(100);

    /**
     * A stream that sends a chunk every 100 ms outlasts an idle timeout of 5 seconds, although the whole stream takes
     * 6 seconds. A chunk that comes up to 4.9 seconds late still comes in time (#539).
     */
    @Test
    void aStreamThatKeepsSendingOutlastsTheIdleTimeout() throws Exception {
        final var server = new ChunkedStream();
        final var idleTimeout = Duration.ofSeconds(5);
        final var chunks = 60;
        final var sender = Thread.ofVirtual().start(() -> {
            for (int chunkIndex = 0; chunkIndex < chunks; chunkIndex++) {
                server.send("chunk " + chunkIndex + "\n");
                pause(SHORT_GAP_MILLIS);
            }
            server.end();
        });

        try (var stream = new IdleTimeoutInputStream(server, idleTimeout)) {
            final var started = System.nanoTime();
            final var text = new String(stream.readAllBytes(), UTF_8);

            assertThat(text).startsWith("chunk 0\n").endsWith("chunk " + (chunks - 1) + "\n");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(idleTimeout);
        }
        sender.join();
    }

    @Test
    void aStreamThatGoesSilentIsClosedAndEveryReadAfterThatFails() throws IOException {
        final var server = new ChunkedStream();
        server.send("first");

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThat(stream.read(new byte[5], 0, 5)).isEqualTo(5);

            assertThatThrownBy(() -> stream.read(new byte[5], 0, 5))
                    .isInstanceOfSatisfying(IdleTimeoutException.class, timeout -> {
                        assertThat(timeout.idleTimeout()).isEqualTo(IDLE_TIMEOUT);
                        assertThat(timeout)
                                .hasMessage("No data for 0 s")
                                .hasCauseInstanceOf(IOException.class);
                    });
            assertThat(server.closed).isTrue();
            assertThatThrownBy(stream::read).isInstanceOf(IdleTimeoutException.class);
        }
    }

    /**
     * Suppose that closing a stream makes it report its end, rather than fail. The stream still fails, because it
     * didn't end: it was cut off.
     */
    @Test
    void aStreamThatEndsWhenClosedStillFails() throws IOException {
        final var server = new ChunkedStream();
        server.endOnClose = true;

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThatThrownBy(stream::read)
                    .isInstanceOf(IdleTimeoutException.class)
                    .hasNoCause();
        }
    }

    /**
     * Closing the stream wakes a read. That read reports the close's failure, even when the close fails after waking
     * it.
     */
    @Test
    void aFailureToCloseTheStreamIsReportedWithTheTimeout() throws IOException {
        final var server = new ChunkedStream();
        server.endOnClose = true;
        final var closeFailure = new IOException("can't close");
        server.closeFailure = closeFailure;
        server.closeFailureDelay = CLOSE_FAILURE_DELAY;

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThatThrownBy(stream::read)
                    .isInstanceOf(IdleTimeoutException.class)
                    .satisfies(timeout -> assertThat(timeout.getSuppressed()).containsExactly(closeFailure));
            // closing the stream when the test ends shouldn't fail again
            server.closeFailure = null;
        }
    }

    /**
     * A read on an interrupted thread doesn't wait for a close that hasn't ended. The read reports the timeout without
     * the note that a wait would add, and the thread stays interrupted.
     */
    @Test
    void anInterruptedReadDoesntWaitForTheCloseAndStaysInterrupted() throws IOException {
        final var server = new ChunkedStream();
        server.endOnClose = true;
        final var closeHeld = new CountDownLatch(1);
        server.closeHeldUntil = closeHeld;

        final var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT);
        try {
            assertThatThrownBy(stream::read).isInstanceOf(IdleTimeoutException.class);
            currentThread().interrupt();

            assertThatThrownBy(stream::read)
                    .isInstanceOf(IdleTimeoutException.class)
                    .satisfies(timeout -> assertThat(timeout.getSuppressed()).isEmpty());
            assertThat(currentThread().isInterrupted()).isTrue();
        } finally {
            // the next test mustn't start interrupted, and the watchdog is one thread for every stream
            Thread.interrupted();
            closeHeld.countDown();
            stream.close();
        }
    }

    /**
     * A close that hasn't ended holds the read only up to the read's wait. Then the timeout notes that the close hadn't
     * ended, instead of the close's failure.
     */
    @Test
    void aCloseThatHasntEndedIsNotedAndHoldsTheReadOnlyUpToItsWait() throws IOException {
        final var server = new ChunkedStream();
        server.endOnClose = true;
        final var closeHeld = new CountDownLatch(1);
        server.closeHeldUntil = closeHeld;

        final var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT);
        try {
            assertTimeoutPreemptively(
                    IDLE_TIMEOUT.multipliedBy(5),
                    () -> assertThatThrownBy(stream::read)
                            .isInstanceOf(IdleTimeoutException.class)
                            .satisfies(timeout -> assertThat(timeout.getSuppressed())
                                    .singleElement()
                                    .satisfies(note -> assertThat(note)
                                            .hasMessage("Closing the stream underneath hadn't ended after PT0.3S")))
            );
        } finally {
            // the watchdog is one thread for every stream: never leave it held
            closeHeld.countDown();
            stream.close();
        }
    }

    /** A read that fails before the stream goes silent fails with its own exception, not a timeout. */
    @Test
    void aReadThatFailsBeforeTheTimeoutFailsWithItsOwnException() throws IOException {
        final var server = new ChunkedStream();
        server.closed = true;

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThatThrownBy(stream::read)
                    .isExactlyInstanceOf(IOException.class)
                    .hasMessage("closed");
            assertThatThrownBy(() -> stream.read(new byte[4], 0, 4))
                    .isExactlyInstanceOf(IOException.class)
                    .hasMessage("closed");
        }
    }

    /**
     * A read waits for the close at most 5 s, however long the idle timeout is. So the wait stays inside D406's minute
     * between the hops.
     */
    @Test
    void theWaitForTheCloseIsTheIdleTimeoutOrFiveSecondsWhicheverIsShorter() {
        assertThat(IdleTimeoutInputStream.closeWaitFor(IDLE_TIMEOUT)).isEqualTo(IDLE_TIMEOUT);
        assertThat(IdleTimeoutInputStream.closeWaitFor(Duration.ofMinutes(5))).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void aStreamThatEndsInTimeIsntCutOffAndClosingItStopsTheWatch() throws Exception {
        final var server = new ChunkedStream();
        server.send("all of it");
        server.end();

        final var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT);
        assertThat(new String(stream.readAllBytes(), UTF_8)).isEqualTo("all of it");
        stream.close();
        assertThat(server.closed).isTrue();
        server.closed = false;
        pause(IDLE_TIMEOUT.toMillis() * 2);

        assertThat(server.closed).isFalse();
    }

    /**
     * A stream that was cut off fails at once. It doesn't wait on the stream underneath, whatever the stream underneath
     * would do.
     */
    @Test
    void aStreamCutOffFailsAtOnceWithoutWaitingOnTheStreamUnderneath() throws IOException {
        final var server = new ChunkedStream();
        server.endOnClose = true;

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThatThrownBy(stream::read).isInstanceOf(IdleTimeoutException.class);
            // the stream underneath would now wait for data that never comes
            server.closed = false;

            // less than the idle timeout, which a read would wait if the watchdog's close hadn't ended
            assertTimeoutPreemptively(IDLE_TIMEOUT.minusMillis(50), () -> {
                assertThatThrownBy(stream::read).isInstanceOf(IdleTimeoutException.class);
                assertThatThrownBy(() -> stream.read(new byte[4], 0, 4)).isInstanceOf(IdleTimeoutException.class);
            });
        }
    }

    @Test
    void aByteReadThatWaitsWhenTheStreamIsCutOffFails() throws IOException {
        final var server = new ChunkedStream();

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThatThrownBy(stream::read)
                    .isInstanceOf(IdleTimeoutException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    void aStreamReadAByteAtATimeKeepsItsData() throws IOException {
        final var server = new ChunkedStream();
        server.send("ab");
        server.end();

        try (var stream = new IdleTimeoutInputStream(server, IDLE_TIMEOUT)) {
            assertThat(stream.read()).isEqualTo('a');
            assertThat(stream.read()).isEqualTo('b');
            assertThat(stream.read()).isEqualTo(-1);
        }
    }

    private static void pause(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }

    /**
     * A server's streamed answer, sent chunk by chunk. A read waits for the next chunk. As in the JDK's HTTP client,
     * closing the stream from another thread wakes the read.
     */
    private static final class ChunkedStream extends InputStream {
        private static final byte[] END = new byte[0];

        private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
        private byte[] chunk = new byte[0];
        private int chunkPosition;
        volatile boolean closed;
        /** When a close wakes a read, whether the read reports the stream's end, rather than failing. */
        volatile boolean endOnClose;
        volatile @Nullable IOException closeFailure;
        /** How long a failing close waits before it throws {@link #closeFailure}, once it has woken a read. */
        volatile Duration closeFailureDelay = Duration.ZERO;
        /**
         * If set, a close that has woken a read waits for this latch before it ends. The latch models a close that
         * hasn't ended yet.
         */
        volatile @Nullable CountDownLatch closeHeldUntil;

        void send(final String text) {
            chunks.add(text.getBytes(UTF_8));
        }

        void end() {
            chunks.add(END);
        }

        @Override
        public int read() throws IOException {
            final var oneByte = new byte[1];
            return read(oneByte, 0, 1) < 0 ? -1 : oneByte[0] & 0xff;
        }

        @Override
        public int read(
                final byte[] buffer,
                final int offset,
                final int length
        ) throws IOException {
            if (chunkPosition == chunk.length) {
                if (closed) {
                    if (endOnClose) {
                        return -1;
                    }
                    throw new IOException("closed");
                }
                try {
                    chunk = chunks.take();
                } catch (InterruptedException exception) {
                    currentThread().interrupt();
                    throw new IOException("interrupted", exception);
                }
                chunkPosition = 0;
                if (chunk == END) {
                    if (closed && !endOnClose) {
                        throw new IOException("closed");
                    }
                    return -1;
                }
            }
            final var count = Math.min(length, chunk.length - chunkPosition);
            System.arraycopy(chunk, chunkPosition, buffer, offset, count);
            chunkPosition += count;
            return count;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            chunks.add(END);
            final var heldUntil = closeHeldUntil;
            if (heldUntil != null) {
                try {
                    heldUntil.await();
                } catch (InterruptedException exception) {
                    currentThread().interrupt();
                    throw new IOException("interrupted", exception);
                }
            }
            final var failure = closeFailure;
            if (failure != null) {
                // a close that wakes the read before it fails, as a slow one does
                pause(closeFailureDelay.toMillis());
                throw failure;
            }
        }
    }
}
