package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.FAKE;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import eu.rekawek.toxiproxy.Proxy;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * #116: once a stream has started, its 200 is sent, so a failure reaches the client as an error event, which OpenAI's
 * SDKs raise, and the stream ends without {@code [DONE]}.
 */
class MidStreamFailureTest extends FunctionalTest {
    private static final String STREAM_PROFILE = "%s/%s".formatted(FAKE, STREAM_MODEL);

    @Test
    void aProviderStreamThatBreaksOffEndsWithDecksErrorEvent() throws Exception {
        final var error = errorAfterTwoEvents(STACK.providerProxy());
        assertThat(error.path("type").asString()).isEqualTo("upstream_error");
        assertThat(error.path("message").asString())
                .isEqualTo("Provider " + FAKE + "'s stream broke off");
    }

    @Test
    void aDeckStreamThatBreaksOffEndsWithDealersErrorEvent() throws Exception {
        final var error = errorAfterTwoEvents(STACK.deckOpenAiProxy());
        assertThat(error.path("type").asString()).isEqualTo("server_error");
        assertThat(error.path("message").asString())
                .isEqualTo("DECK server " + FAKE + "'s stream broke off");
    }

    /** Breaks {@code connection} after the client got two events, and returns the error the stream then ends with. */
    private static JsonNode errorAfterTwoEvents(final Proxy connection) throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 20, Duration.ofSeconds(10));
        final var sessionId = newSessionId();
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            assertThat(chat.nextDataEvent()).isNotNull();
            assertThat(chat.nextDataEvent()).isNotNull();
            connection.disable();
            final var remainingEvents = chat.remainingDataEvents();
            assertThat(remainingEvents).noneMatch(ArrivedEvent::done);
            assertThat(remainingEvents.getLast().error()).isTrue();
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(DealerState.session(AGENT_A, sessionId).path("in_flight").asInt()).isZero());
            return remainingEvents.getLast().json().path("error");
        }
    }
}
