package com.strgmai.deck.openai.client;

import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.CHUNK;
import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.DONE;
import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.ERROR;
import static com.strgmai.util.Nulls.mapNullable;
import static java.util.stream.Collectors.joining;

import com.strgmai.deck.exception.ProviderStreamFailedException;
import com.strgmai.deck.openai.model.ProviderChatEvent;
import com.strgmai.deck.openai.model.ProviderUsage;
import com.strgmai.types.ModelName;
import com.strgmai.util.JsonFields;
import com.strgmai.util.ServerSentEvent;
import com.strgmai.util.ServerSentEventReader;
import java.io.IOException;
import java.io.InputStream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The provider's server-sent events for one chat completion, read one event at a time. Each chunk names the model by
 * its definition's name, which replaces the provider's own: that never leaves DECK. Close it to release the connection.
 */
public final class ProviderChatStream implements AutoCloseable {
    /** The data of the event that ends a successful completion. */
    private static final String DONE_DATA = "[DONE]";
    private static final String DATA_LINE_PREFIX = "data:";
    private static final String MODEL_FIELD = "model";

    private final ServerSentEventReader events;
    private final ObjectMapper mapper;
    /** Names the provider in errors, e.g. "Provider nebius". */
    private final String providerLabel;
    /** The name DEALER knows the model by: its definition's. */
    private final ModelName servedModelName;

    ProviderChatStream(
            final InputStream events,
            final ObjectMapper mapper,
            final String providerLabel,
            final ModelName servedModelName
    ) {
        this.events = new ServerSentEventReader(events);
        this.mapper = mapper;
        this.providerLabel = providerLabel;
        this.servedModelName = servedModelName;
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
            throw new ProviderStreamFailedException(
                    providerLabel + "'s stream broke off",
                    exception
            );
        }
        if (event == null) {
            return null;
        }
        if (event.data().contains(DONE_DATA)) {
            return new ProviderChatEvent(event.text(), DONE, null, 0);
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
        final var kind = chunks.stream().anyMatch(chunk -> chunk.path("error").isObject()) ? ERROR : CHUNK;
        final var text = chunks.stream().anyMatch(chunk -> chunk.has(MODEL_FIELD)) ? withServedModelName(event.text()) : event.text();
        return new ProviderChatEvent(
                text,
                kind,
                mapNullable(usageChunk, chunk -> providerUsage(chunk.path("usage"))),
                contentChars
        );
    }

    /** The event's text, each chunk that names a model naming the served one instead; its other lines as they were. */
    private String withServedModelName(final String eventText) {
        return eventText.lines()
                .map(this::withServedModelNameInLine)
                .collect(joining("\n", "", "\n"));
    }

    private String withServedModelNameInLine(final String line) {
        if (!line.startsWith(DATA_LINE_PREFIX)) {
            return line;
        }
        final var eventData = line.substring(DATA_LINE_PREFIX.length()).trim();
        if (!eventData.startsWith("{")) {
            return line;
        }
        final var chunk = (ObjectNode) mapper.readTree(eventData);
        if (!chunk.has(MODEL_FIELD)) {
            return line;
        }
        chunk.put(MODEL_FIELD, servedModelName.value());
        return DATA_LINE_PREFIX + " " + chunk;
    }

    private static ProviderUsage providerUsage(final JsonNode usage) {
        return new ProviderUsage(
                JsonFields.number(usage.path("prompt_tokens")),
                JsonFields.number(usage.path("prompt_tokens_details").path("cached_tokens")),
                JsonFields.number(usage.path("completion_tokens"))
        );
    }

    @Override
    public void close() throws IOException {
        events.close();
    }
}
