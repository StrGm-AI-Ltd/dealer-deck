package com.strgmai.deck.client;

import com.strgmai.deck.exception.ProviderStreamFailedException;
import com.strgmai.deck.model.UpstreamChatEvent;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/**
 * A chat completion streaming from the server behind DECK, a provider or a board's inference server, in DECK's own
 * terms, whatever API the server speaks (D405). An adapter for each API reads the server's stream and throws DECK's own
 * exceptions: {@link OpenAiCompatibleChatStream} for OpenAI's chat API. Close it to release the connection.
 */
public interface UpstreamChatStream extends AutoCloseable {
    /**
     * The next event, or null once the server has ended the stream. A stream that breaks off is a
     * {@link ProviderStreamFailedException}.
     */
    @Nullable UpstreamChatEvent nextEvent();

    @Override
    void close() throws IOException;
}
