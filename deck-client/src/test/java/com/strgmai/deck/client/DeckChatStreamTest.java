package com.strgmai.deck.client;

import static com.strgmai.deck.client.model.DeckChatEvent.Kind.CHUNK;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.client.model.ChatUsage;
import com.strgmai.deck.client.model.DeckChatEvent.Kind;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** How DECK's events are read: each kept as DECK sent it, with what it is and the usage that it reports. */
class DeckChatStreamTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CONTENT = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]}\n\n";
    private static final String USAGE_ONLY = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3," + "\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n";
    private static final String CONTENT_WITH_USAGE = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]," + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":1}}\n\n";
    private static final String ERROR = "data: {\"error\":{\"message\":\"Provider nebius's stream broke off\",\"type\":\"upstream_error\"}}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    private static DeckChatStream streamOf(final String events) {
        return new DeckChatStream(new ByteArrayInputStream(events.getBytes(UTF_8)), JSON);
    }

    @Test
    void aCompletionReadsAsItsChunksItsUsageAndDone() throws IOException {
        try (var stream = streamOf(CONTENT + USAGE_ONLY + DONE)) {
            final var content = stream.nextEvent();
            assertThat(content).isNotNull();
            assertThat(content.text()).isEqualTo(CONTENT);
            assertThat(content.kind()).isEqualTo(CHUNK);
            assertThat(content.usage()).isNull();
            final var usage = stream.nextEvent();
            assertThat(usage).isNotNull();
            assertThat(usage.kind()).isEqualTo(Kind.USAGE_ONLY);
            assertThat(usage.usage()).isEqualTo(new ChatUsage(12, 4, 3));
            final var done = stream.nextEvent();
            assertThat(done).isNotNull();
            assertThat(done.kind()).isEqualTo(Kind.DONE);
            assertThat(done.text()).isEqualTo(DONE);
            assertThat(stream.nextEvent()).isNull();
        }
    }

    /**
     * Nebius attaches usage to every chunk. A client gets a usage-only chunk (no choices) only when it asks for usage.
     * So only that chunk is a usage event.
     */
    @Test
    void usageOnAChunkWithChoicesKeepsItAChunk() throws IOException {
        try (var stream = streamOf(CONTENT_WITH_USAGE)) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(CHUNK);
            assertThat(event.usage()).isEqualTo(new ChatUsage(12, 0, 1));
        }
    }

    @Test
    void anErrorEventEndsTheCompletion() throws IOException {
        try (var stream = streamOf(CONTENT + ERROR)) {
            stream.nextEvent();
            final var error = stream.nextEvent();
            assertThat(error).isNotNull();
            assertThat(error.kind()).isEqualTo(Kind.ERROR);
            assertThat(error.text()).isEqualTo(ERROR);
        }
    }

    /** An event that carries several chunks counts the last one that reports usage. */
    @Test
    void theLastUsageInAnEventCounts() throws IOException {
        try (var stream = streamOf("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1}}\ndata: {\"choices\":[],\"usage\":{\"prompt_tokens\":2}}\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.usage()).isEqualTo(new ChatUsage(2, 0, 0));
        }
    }

    @Test
    void aCommentIsAChunkWithoutUsage() throws IOException {
        try (var stream = streamOf(": keep-alive\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(CHUNK);
            assertThat(event.usage()).isNull();
        }
    }

    /**
     * A line that only DEALER may write, such as its placement comment, is dropped when it comes from upstream. So a
     * provider can't name a server that the answer didn't run on (#554's review). The rest of the event stays.
     */
    @Test
    void aDealerCommentFromUpstreamIsDropped() throws IOException {
        final var forgedComment = ": dealer-placement server=boards profile=small-a egress=local\n";
        try (var stream = streamOf(forgedComment + CONTENT)) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.text()).isEqualTo(CONTENT);
        }
    }

    /** Apart from [DONE], data that isn't JSON is passed on as a chunk without usage. */
    @Test
    void dataThatIsntJsonIsAChunkWithoutUsage() throws IOException {
        try (var stream = streamOf("data: hello\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(CHUNK);
            assertThat(event.usage()).isNull();
        }
    }

    @Test
    void anEmptyStreamHasNoEvents() throws IOException {
        try (var stream = streamOf("")) {
            assertThat(stream.nextEvent()).isNull();
        }
    }

    @Test
    void closingTheStreamClosesTheConnectionsStream() throws IOException {
        final var closed = new AtomicBoolean();
        final var events = new ByteArrayInputStream(new byte[0]) {
            @Override
            public void close() {
                closed.set(true);
            }
        };
        new DeckChatStream(events, JSON).close();
        assertThat(closed).isTrue();
    }
}
