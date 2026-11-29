package ai.strgm.deck.openai.client;

import static ai.strgm.util.Nulls.mapNullable;

import ai.strgm.deck.exception.ProviderStreamFailedException;
import ai.strgm.deck.openai.model.ProviderChatEvent;
import ai.strgm.deck.openai.model.ProviderChatEvent.Kind;
import ai.strgm.deck.openai.model.ProviderUsage;
import ai.strgm.util.JsonFields;
import ai.strgm.util.ServerSentEvent;
import ai.strgm.util.ServerSentEventReader;
import java.io.IOException;
import java.io.InputStream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The provider's server-sent events for one chat completion, read one event at a time. Close it to release the connection. */
public final class ProviderChatStream implements AutoCloseable {
    /** The data of the event that ends a successful completion. */
    private static final String DONE_DATA = "[DONE]";

    private final ServerSentEventReader events;
    private final ObjectMapper mapper;
    /** Names the provider in errors, e.g. "Provider nebius". */
    private final String providerLabel;

    ProviderChatStream(
            final InputStream events,
            final ObjectMapper mapper,
            final String providerLabel
    ) {
        this.events = new ServerSentEventReader(events);
        this.mapper = mapper;
        this.providerLabel = providerLabel;
    }

    /**
     * The next event, or null once the provider has ended the stream. Throws {@link ProviderStreamFailedException} when
     * the stream breaks off.
     */
    public @Nullable ProviderChatEvent nextEvent() {
        final ServerSentEvent event;
        try {
            event = events.nextEvent();
        } catch (IOException exception) {
            throw new ProviderStreamFailedException(providerLabel + "'s stream broke off", exception);
        }
        if (event == null) {
            return null;
        }
        if (event.data().contains(DONE_DATA)) {
            return new ProviderChatEvent(event.text(), Kind.DONE, null, 0);
        }
        // a provider sends one chunk per event; if an event carried several, the last one to report usage would count
        final var chunks = event.data().stream()
                .filter(eventData -> eventData.startsWith("{"))
                .map(mapper::readTree)
                .toList();
        final var usageChunk = chunks.stream()
                .filter(chunk -> chunk.path("usage").isObject())
                .reduce((earlierChunk, laterChunk) -> laterChunk)
                .orElse(null);
        final var contentChars = chunks.stream()
                .flatMap(chunk -> chunk.path("choices").valueStream())
                .mapToLong(choice -> JsonFields.text(choice.path("delta").path("content")).length())
                .sum();
        final var kind = chunks.stream().anyMatch(chunk -> chunk.path("error").isObject()) ? Kind.ERROR : Kind.CHUNK;
        return new ProviderChatEvent(event.text(), kind, mapNullable(usageChunk, chunk -> providerUsage(chunk.path("usage"))), contentChars);
    }

    private static ProviderUsage providerUsage(final JsonNode usage) {
        return new ProviderUsage(JsonFields.number(usage.path("prompt_tokens")), JsonFields.number(usage.path("prompt_tokens_details").path("cached_tokens")),
                JsonFields.number(usage.path("completion_tokens")));
    }

    @Override
    public void close() throws IOException {
        events.close();
    }
}
