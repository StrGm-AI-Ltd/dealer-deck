package com.strgmai.openai.client;

import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.CHUNK;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.DONE;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.ERROR;
import static com.strgmai.util.Nulls.mapNullable;
import static java.util.stream.Collectors.joining;

import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.model.OpenAiChatEvent;
import com.strgmai.openai.client.model.OpenAiUsage;
import com.strgmai.types.ModelName;
import com.strgmai.util.IdleTimeoutException;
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
 * An OpenAI-compatible server's server-sent events for one chat completion, read one event at a time. Each chunk names
 * the model by the name that it's served under, which replaces the server's own name. Close the stream to release the
 * connection.
 */
public final class OpenAiChatStream implements AutoCloseable {
    /** The data of the event that ends a successful completion. */
    private static final String DONE_DATA = "[DONE]";
    private static final String DATA_LINE_PREFIX = "data:";
    private static final String MODEL_FIELD = "model";

    private final ServerSentEventReader events;
    private final ObjectMapper mapper;
    /** Names the server in errors, for example "Provider nebius". */
    private final String serverLabel;
    /** The name that the model is served under. It replaces the server's own name in each chunk. */
    private final ModelName servedModelName;

    OpenAiChatStream(
            final InputStream events,
            final ObjectMapper mapper,
            final String serverLabel,
            final ModelName servedModelName
    ) {
        this.events = new ServerSentEventReader(events);
        this.mapper = mapper;
        this.serverLabel = serverLabel;
        this.servedModelName = servedModelName;
    }

    /**
     * The next event, or null once the server has ended the stream. If the stream breaks off, throws
     * {@link OpenAiStreamBrokeOffException}.
     */
    public @Nullable OpenAiChatEvent nextEvent() {
        final ServerSentEvent event;
        try {
            event = events.nextEvent();
        } catch (IdleTimeoutException exception) {
            throw new OpenAiStreamBrokeOffException(
                    "%s sent nothing for %s s"
                            .formatted(serverLabel, exception.idleTimeout().toSeconds()),
                    exception
            );
        } catch (IOException exception) {
            throw new OpenAiStreamBrokeOffException(
                    serverLabel + "'s stream broke off",
                    exception
            );
        }
        if (event == null) {
            return null;
        }
        if (event.data().contains(DONE_DATA)) {
            return new OpenAiChatEvent(event.text(), DONE, null, 0);
        }
        // a server sends one chunk per event; if an event carried several,
        // the last chunk that reports usage would count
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
        final var reportsError = chunks.stream()
                .anyMatch(chunk -> chunk.path("error").isObject());
        final var namesModel = chunks.stream()
                .anyMatch(chunk -> chunk.has(MODEL_FIELD));
        final var kind = reportsError ? ERROR : CHUNK;
        final var text = namesModel ? withServedModelName(event.text()) : event.text();
        return new OpenAiChatEvent(
                text,
                kind,
                mapNullable(usageChunk, chunk -> usage(chunk.path("usage"))),
                contentChars
        );
    }

    /**
     * The event's text, with each chunk that names a model changed to name the served model instead. The event's other
     * lines stay as they were.
     */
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

    private static OpenAiUsage usage(final JsonNode usage) {
        return new OpenAiUsage(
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
