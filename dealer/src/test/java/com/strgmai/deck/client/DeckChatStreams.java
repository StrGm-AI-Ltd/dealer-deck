package com.strgmai.deck.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.time.Duration;
import com.strgmai.util.IdleTimeoutException;
import tools.jackson.databind.json.JsonMapper;

/**
 * DECK streams for DEALER's tests. The class sits in deck-client's package, so that it can call the package-private
 * constructor that {@link DeckClient} uses.
 */
public final class DeckChatStreams {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DeckChatStreams() {}

    /** A stream that sends {@code events}, then ends. */
    public static DeckChatStream of(final String events) {
        return of(new ByteArrayInputStream(events.getBytes(UTF_8)));
    }

    /** A stream that reads DECK's events from {@code events}. */
    public static DeckChatStream of(final InputStream events) {
        return new DeckChatStream(events, JSON);
    }

    /**
     * A stream that sends {@code events}, then goes silent for longer than {@code idleTimeout}. So its next read throws
     * {@link IdleTimeoutException}.
     */
    public static DeckChatStream goingSilentAfter(
            final String events,
            final Duration idleTimeout
    ) {
        final InputStream silent = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IdleTimeoutException(idleTimeout);
            }
        };
        return of(
                new SequenceInputStream(new ByteArrayInputStream(events.getBytes(UTF_8)), silent)
        );
    }

    /** A stream that sends {@code events}, then fails because its connection is reset. */
    public static DeckChatStream breakingAfter(final String events) {
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        return of(
                new SequenceInputStream(new ByteArrayInputStream(events.getBytes(UTF_8)), broken)
        );
    }
}
