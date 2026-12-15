package com.strgmai.deck.upstream.client;

import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.DONE;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.model.UpstreamChatEvent.Usage;
import com.strgmai.openai.client.OpenAiChatStreams;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException;
import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import java.io.IOException;
import java.net.ConnectException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The adapter for OpenAI's chat API: the client's events and failures, as DECK's own. */
class OpenAiCompatibleChatStreamTest {
    private static final String CHUNK_EVENT = """
            data: {"choices":[{"delta":{"content":"Hello"}}]}

            """;
    private static final String USAGE_EVENT = """
            data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":4}}}

            """;
    private static final String ERROR_EVENT = """
            data: {"error":{"message":"overloaded","type":"server_error"}}

            """;
    private static final String DONE_EVENT = """
            data: [DONE]

            """;
    private static final String REFUSAL_BODY = "{\"error\":{\"message\":\"slow down\"}}";

    @Test
    void eachEventKeepsItsTextAndSaysWhatItIsAndWhatItReports() throws IOException {
        final var events = CHUNK_EVENT + USAGE_EVENT + DONE_EVENT;
        try (var stream = OpenAiCompatibleChatStream.open(() -> OpenAiChatStreams.of(events))) {
            assertThat(stream.nextEvent())
                    .isEqualTo(new UpstreamChatEvent(CHUNK_EVENT, CHUNK, null, 5));
            assertThat(stream.nextEvent())
                    .isEqualTo(new UpstreamChatEvent(USAGE_EVENT, CHUNK, new Usage(12, 4, 3), 0));
            assertThat(stream.nextEvent())
                    .isEqualTo(new UpstreamChatEvent(DONE_EVENT, DONE, null, 0));
            assertThat(stream.nextEvent()).isNull();
        }
    }

    @Test
    void theServersErrorEventIsAnError() throws IOException {
        try (var stream = OpenAiCompatibleChatStream.open(() -> OpenAiChatStreams.of(ERROR_EVENT))) {
            final var event = stream.nextEvent();
            assertThat(event).isNotNull();
            assertThat(event.kind()).isEqualTo(ERROR);
        }
    }

    @Test
    void aStreamThatBreaksOffFails() throws IOException {
        try (var stream = OpenAiCompatibleChatStream.open(() -> OpenAiChatStreams.breakingAfter(""))) {
            assertThatThrownBy(stream::nextEvent)
                    .isInstanceOf(UpstreamStreamFailedException.class)
                    .hasMessage(OpenAiChatStreams.SERVER_LABEL + "'s stream broke off")
                    .hasCauseInstanceOf(OpenAiStreamBrokeOffException.class);
        }
    }

    @Test
    void closingItClosesTheServersStream() throws IOException {
        final var closed = new AtomicBoolean();

        OpenAiCompatibleChatStream.open(() -> OpenAiChatStreams.of(DONE_EVENT, () -> closed.set(true)))
                .close();

        assertThat(closed).isTrue();
    }

    /** The server's refusal keeps its message, body and Retry-After, under the reason that means the same to DECK. */
    @ParameterizedTest
    @CsvSource({
        "RATE_LIMITED, RATE_LIMITED",
        "CREDENTIAL_REJECTED, CREDENTIAL_REJECTED",
        "REQUEST_REJECTED, REQUEST_REJECTED",
        "UNAVAILABLE, UNAVAILABLE",
        "UNREADABLE, UNREADABLE"
    })
    void aRefusalIsAProviderError(
            final OpenAiErrorResponseException.Reason clientReason,
            final UpstreamRefusedException.Reason deckReason
    ) {
        final var refusal = new OpenAiErrorResponseException(
                clientReason,
                "Provider nebius error 429",
                REFUSAL_BODY,
                "7",
                null
        );

        assertThatThrownBy(() -> OpenAiCompatibleChatStream.open(() -> {
            throw refusal;
        }))
                .isInstanceOfSatisfying(UpstreamRefusedException.class, error -> {
                    assertThat(error.reason()).isEqualTo(deckReason);
                    assertThat(error.upstreamErrorBody()).isEqualTo(REFUSAL_BODY);
                    assertThat(error.retryAfter()).isEqualTo("7");
                })
                .hasMessage("Provider nebius error 429")
                .hasCause(refusal);
    }

    @Test
    void aServerThatCantBeReachedIsUnreachable() {
        final var unreachable = new OpenAiUnreachableException(
                "Provider nebius unreachable: Connection refused",
                false,
                new ConnectException("Connection refused")
        );

        assertThatThrownBy(() -> OpenAiCompatibleChatStream.open(() -> {
            throw unreachable;
        }))
                .isInstanceOfSatisfying(
                        UpstreamUnreachableException.class,
                        upstreamUnreachable -> assertThat(upstreamUnreachable.timedOut()).isFalse()
                )
                .hasMessage("Provider nebius unreachable: Connection refused")
                .hasCause(unreachable);
    }
}
