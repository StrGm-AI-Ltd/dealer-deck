package ai.strgm.deck.openai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.strgm.deck.exception.ProviderStreamFailedException;
import ai.strgm.deck.openai.model.ProviderChatEvent.Kind;
import ai.strgm.deck.openai.model.ProviderUsage;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** How the provider's events are read: each kept as sent, with what it is, the usage it reports and its text's length. */
class ProviderChatStreamTest {
    @Test
    void aCompletionReadsAsItsChunksItsUsageAndDone() throws IOException {
        try (var stream = ProviderChatStreams.of("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}},{\"delta\":{\"content\":\"!\"}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n"
                + "data: [DONE]\n\n")) {
            final var content = stream.nextEvent();
            assertThat(content).isNotNull();
            assertThat(content.kind()).isEqualTo(Kind.CHUNK);
            assertThat(content.contentChars()).isEqualTo(6);
            assertThat(content.usage()).isNull();
            final var usage = stream.nextEvent();
            assertThat(usage).isNotNull();
            assertThat(usage.usage()).isEqualTo(new ProviderUsage(12, 4, 3));
            final var done = stream.nextEvent();
            assertThat(done).isNotNull();
            assertThat(done.kind()).isEqualTo(Kind.DONE);
            assertThat(done.text()).isEqualTo("data: [DONE]\n\n");
            assertThat(stream.nextEvent()).isNull();
        }
    }

    @Test
    void anErrorEventIsAnError() throws IOException {
        try (var stream = ProviderChatStreams.of("data: {\"error\":{\"message\":\"overloaded\",\"type\":\"server_error\"}}\n\n")) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(Kind.ERROR);
        }
    }

    @Test
    void dataThatIsntJsonIsAChunkWithoutText() throws IOException {
        try (var stream = ProviderChatStreams.of(": keep-alive\n\ndata: hello\n\n")) {
            final var comment = stream.nextEvent();
            assertThat(comment).isNotNull();
            assertThat(comment.kind()).isEqualTo(Kind.CHUNK);
            final var notJson = stream.nextEvent();
            assertThat(notJson).isNotNull();
            assertThat(notJson.kind()).isEqualTo(Kind.CHUNK);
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
