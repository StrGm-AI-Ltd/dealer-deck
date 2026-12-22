package com.strgmai.openai.client;

import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.CHUNK;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.DONE;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.model.OpenAiUsage;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * How a server's events are read. Each event is kept as sent, except that its chunks name the served model. Each event
 * is read with what it is, the usage that it reports and its text's length.
 */
class OpenAiChatStreamTest {
    @Test
    void aCompletionReadsAsItsChunksItsUsageAndDone() throws IOException {
        try (var stream = OpenAiChatStreams.of("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}},{\"delta\":{\"content\":\"!\"}}]}\n\n"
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
            assertThat(usage.usage()).isEqualTo(new OpenAiUsage(12, 4, 3));
            final var done = stream.nextEvent();
            assertThat(done).isNotNull();
            assertThat(done.kind()).isEqualTo(DONE);
            assertThat(done.text()).isEqualTo("data: [DONE]\n\n");
            assertThat(stream.nextEvent()).isNull();
        }
    }

    /** The server's own name for the model never reaches the caller: each chunk names the model it's served under. */
    @Test
    void eachChunkNamesTheServedModelInsteadOfTheServersAndKeepsItsOtherLines() throws IOException {
        try (var stream = OpenAiChatStreams.of("id: 7\ndata: {\"id\":\"c1\",\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\n\n"
                + "data: {\"id\":\"c1\",\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\n")) {
            final var chunk = stream.nextEvent();
            assertThat(chunk).isNotNull();
            assertThat(chunk.text())
                    .isEqualTo(
                            "id: 7\ndata: {\"id\":\"c1\",\"model\":\"" + OpenAiChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n\n"
                    );
            // a stream that ends without the blank line that ends an event keeps its last line's end
            final var lastChunk = stream.nextEvent();
            assertThat(lastChunk).isNotNull();
            assertThat(lastChunk.text())
                    .isEqualTo(
                            "data: {\"id\":\"c1\",\"model\":\"" + OpenAiChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n"
                    );
        }
    }

    /** In an event with several data lines, only a chunk that names a model changes; the others stay as they were. */
    @Test
    void onlyTheChunksThatNameAModelChange() throws IOException {
        try (var stream = OpenAiChatStreams.of("data: {\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\ndata: {\"choices\":[]}\ndata: hello\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.text())
                    .isEqualTo(
                            "data: {\"model\":\"" + OpenAiChatStreams.SERVED_MODEL_NAME + "\",\"choices\":[]}\n" + "data: {\"choices\":[]}\ndata: hello\n\n"
                    );
        }
    }

    @Test
    void anErrorEventIsAnError() throws IOException {
        try (var stream = OpenAiChatStreams.of("data: {\"error\":{\"message\":\"overloaded\",\"type\":\"server_error\"}}\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(ERROR);
        }
    }

    @Test
    void dataThatIsntJsonIsAChunkWithoutText() throws IOException {
        try (var stream = OpenAiChatStreams.of(": keep-alive\n\ndata: hello\n\n")) {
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
        final var stream = OpenAiChatStreams.breakingAfter("data: {\"choices\":[]}\n\n");
        assertThat(stream.nextEvent()).isNotNull();
        assertThatThrownBy(stream::nextEvent)
                .isInstanceOf(OpenAiStreamBrokeOffException.class)
                .hasMessage("Provider nebius's stream broke off")
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void closingItClosesTheServersConnection() throws IOException {
        final var closed = new AtomicBoolean();

        OpenAiChatStreams.of("data: [DONE]\n\n", () -> closed.set(true)).close();

        assertThat(closed).isTrue();
    }
}
