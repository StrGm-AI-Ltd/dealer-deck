package com.strgmai.deck.service;

import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.model.UpstreamChatEvent;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * A chat completion streaming from the upstream server. The upstream server is the server behind DECK that answers the
 * chat: a provider, or a board's inference server. Whatever API the server speaks, the stream is in DECK's own terms
 * (D405). An adapter for each API reads the server's stream and throws DECK's own exceptions:
 * {@code OpenAiCompatibleChatStream} for OpenAI's chat API. Close the stream to release the connection.
 */
public interface UpstreamChatStream extends AutoCloseable {
    /**
     * The next event, or null once the server has ended the stream. A stream that breaks off is an
     * {@link UpstreamStreamFailedException}.
     */
    @Nullable UpstreamChatEvent nextEvent();

    @Override
    void close() throws IOException;
}
