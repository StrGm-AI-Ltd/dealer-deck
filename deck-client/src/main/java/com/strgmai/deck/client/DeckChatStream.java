package com.strgmai.deck.client;

import static com.strgmai.deck.client.model.DeckChatEvent.Kind.CHUNK;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.DONE;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.ERROR;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.USAGE_ONLY;

import com.strgmai.deck.client.model.ChatUsage;
import com.strgmai.deck.client.model.DeckChatEvent;
import com.strgmai.util.JsonFields;
import com.strgmai.util.ServerSentEventReader;
import java.io.IOException;
import java.io.InputStream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** A chat completion's server-sent events, read one event at a time. Close it to release the connection. */
public final class DeckChatStream implements AutoCloseable {
    /** The data of the event that ends a successful completion. */
    private static final String DONE_DATA = "[DONE]";

    private final ServerSentEventReader events;
    private final ObjectMapper mapper;

    DeckChatStream(final InputStream events, final ObjectMapper mapper) {
        this.events = new ServerSentEventReader(events);
        this.mapper = mapper;
    }

    /** The next event, or null once DECK has ended the stream. */
    public @Nullable DeckChatEvent nextEvent() throws IOException {
        final var event = events.nextEvent();
        if (event == null) {
            return null;
        }
        if (event.data().contains(DONE_DATA)) {
            return new DeckChatEvent(event.text(), DONE, null);
        }
        final var chunks = event.data().stream()
                .filter(eventData -> eventData.startsWith("{"))
                .map(mapper::readTree)
                .toList();
        if (chunks.stream().anyMatch(chunk -> chunk.path("error").isObject())) {
            return new DeckChatEvent(event.text(), ERROR, null);
        }
        // DECK sends one chunk per event; if an event carried several, the last chunk that reports usage would count
        final var usageChunk = chunks.stream()
                .filter(chunk -> chunk.path("usage").isObject())
                .reduce((earlierChunk, laterChunk) -> laterChunk)
                .orElse(null);
        if (usageChunk == null) {
            return new DeckChatEvent(event.text(), CHUNK, null);
        }
        final var usage = usageChunk.path("usage");
        // Nebius attaches usage to every chunk. A client gets a usage-only chunk (no choices) only when it asks for
        // usage. So only that chunk is a usage event.
        return new DeckChatEvent(
                event.text(),
                usageChunk.path("choices").isEmpty() ? USAGE_ONLY : CHUNK,
                new ChatUsage(
                        JsonFields.number(usage.path("prompt_tokens")),
                        JsonFields.number(
                                usage.path("prompt_tokens_details").path("cached_tokens")
                        ),
                        JsonFields.number(usage.path("completion_tokens"))
                )
        );
    }

    @Override
    public void close() throws IOException {
        events.close();
    }
}
