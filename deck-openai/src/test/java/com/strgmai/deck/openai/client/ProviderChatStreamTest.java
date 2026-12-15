package com.strgmai.deck.openai.client;

import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.CHUNK;
import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.DONE;
import static com.strgmai.deck.openai.model.ProviderChatEvent.Kind.ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.exception.ProviderStreamFailedException;
import com.strgmai.deck.openai.model.ProviderUsage;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * How the provider's events are read: each kept as sent, except that its chunks name the served model, with what it is,
 * the usage it reports and its text's length.
 */
class ProviderChatStreamTest {
    @Test
    void aCompletionReadsAsItsChunksItsUsageAndDone() throws IOException {
        try (var stream = ProviderChatStreams.of("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}},{\"delta\":{\"content\":\"!\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n"
                + "data: [DONE]\n\n")) {
            final var content = stream.nextEvent();
            assertThat(content).isNotNull();
            assertThat(content.kind()).isEqualTo(CHUNK);
            assertThat(content.contentChars()).isEqualTo(6);
            assertThat(content.usage()).isNull();
            assertThat(content.text())
                    .isEqualTo(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}},{\"delta\":{\"content\":\"!\"}}]}\n\n"
                    );
            final var usage = stream.nextEvent();
            assertThat(usage).isNotNull();
            assertThat(usage.usage()).isEqualTo(new ProviderUsage(12, 4, 3));
            final var done = stream.nextEvent();
            assertThat(done).isNotNull();
            assertThat(done.kind()).isEqualTo(DONE);
            assertThat(done.text()).isEqualTo("data: [DONE]\n\n");
            assertThat(stream.nextEvent()).isNull();
        }
    }

    /** The provider's name for the model never leaves DECK: each chunk names the model by its definition's name. */
    @Test
    void eachChunkNamesTheServedModelInsteadOfTheProvidersAndKeepsItsOtherLines() throws IOException {
        try (var stream = ProviderChatStreams.of("id: 7\ndata: {\"id\":\"c1\",\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\n\n"
                + "data: {\"id\":\"c1\",\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\n")) {
            final var chunk = stream.nextEvent();
            assertThat(chunk).isNotNull();
            assertThat(chunk.text())
                    .isEqualTo(
                            "id: 7\ndata: {\"id\":\"c1\",\"model\":\"" + ProviderChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n\n"
                    );
            // a stream that ends without the blank line that ends an event keeps its last line's end
            final var lastChunk = stream.nextEvent();
            assertThat(lastChunk).isNotNull();
            assertThat(lastChunk.text())
                    .isEqualTo(
                            "data: {\"id\":\"c1\",\"model\":\"" + ProviderChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n"
                    );
        }
    }

    /** In an event with several data lines, only a chunk that names a model changes; the others stay as they were. */
    @Test
    void onlyTheChunksThatNameAModelChange() throws IOException {
        try (var stream = ProviderChatStreams.of("data: {\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\ndata: {\"choices\":[]}\ndata: hello\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.text())
                    .isEqualTo(
                            "data: {\"model\":\"" + ProviderChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n" + "data: {\"choices\":[]}\ndata: hello\n\n"
                    );
        }
    }

    @Test
    void anErrorEventIsAnError() throws IOException {
        try (var stream = ProviderChatStreams.of("data: {\"error\":{\"message\":\"overloaded\",\"type\":\"server_error\"}}\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(ERROR);
        }
    }

    @Test
    void dataThatIsntJsonIsAChunkWithoutText() throws IOException {
        try (var stream = ProviderChatStreams.of(": keep-alive\n\ndata: hello\n\n")) {
            final var comment = stream.nextEvent();
            assertThat(comment).isNotNull();
            assertThat(comment.kind()).isEqualTo(CHUNK);
            final var notJson = stream.nextEvent();
            assertThat(notJson).isNotNull();
            assertThat(notJson.kind()).isEqualTo(CHUNK);
            assertThat(notJson.contentChars()).isZero();
        }
    }

    @Test
    void aStreamThatBreaksOffThrowsTheDomainsException() {
        final var stream = ProviderChatStreams.breakingAfter("data: {\"choices\":[]}\n\n");
        assertThat(stream.nextEvent()).isNotNull();
        assertThatThrownBy(stream::nextEvent)
                .isInstanceOf(ProviderStreamFailedException.class)
                .hasMessage("Provider nebius's stream broke off")
                .hasCauseInstanceOf(IOException.class);
    }
}
