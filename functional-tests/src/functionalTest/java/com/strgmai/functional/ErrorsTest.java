package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static com.strgmai.functional.DealerDeckStack.STREAM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A failure before the stream starts is an error response, with the documented status and error body. */
class ErrorsTest extends FunctionalTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /**
     * When the provider's stream is broken: after its headers, before its first whole event, within a keep-alive
     * interval.
     */
    private static final Duration BREAK_AFTER = Duration.ofMillis(300);

    @Test
    void aRequestWithoutAClientKeyIsUnauthorized() throws Exception {
        try (var chat = Chats.send(STACK.dealer().resolve("/v1/chat/completions"), null, newSessionId(),
                "{\"model\":\"" + STREAM_PROFILE + "\",\"stream\":true,\"messages\":[]}")) {
            assertThat(chat.status()).isEqualTo(401);
            assertThat(errorType(chat)).isEqualTo("authentication_error");
        }
    }

    @Test
    void aRequestThatDoesntStreamIsRejected() throws Exception {
        try (var chat = Chats.send(STACK.dealer().resolve("/v1/chat/completions"), AGENT_A_KEY, newSessionId(),
                "{\"model\":\"" + STREAM_PROFILE + "\",\"stream\":false,\"messages\":[]}")) {
            assertThat(chat.status()).isEqualTo(400);
            assertThat(errorType(chat)).isEqualTo("invalid_request_error");
        }
    }

    @Test
    void aModelThatNoProfileServesIsNotFound() throws Exception {
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), "no-such-model", false, 50)) {
            assertThat(chat.status()).isEqualTo(404);
            assertThat(errorType(chat)).isEqualTo("model_not_found");
        }
    }

    /** A failure within the first keep-alive interval is still an error status, with the provider's own body. */
    @Test
    void theProvidersRateLimitReachesTheClientAsA429() throws Exception {
        ProviderStubs.answersWith(
                STREAM_MODEL,
                429,
                "{\"error\":{\"message\":\"Rate limit reached\",\"type\":\"rate_limit\"}}",
                "7"
        );
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(429);
            assertThat(errorType(chat)).isEqualTo("rate_limit");
        }
    }

    /** A provider that refuses the connection is a 502: only a provider that times out is a 504. */
    @Test
    void aProviderThatRefusesTheConnectionIsA502() throws Exception {
        STACK.providerProxy().disable();
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(502);
            final var error = errorOf(chat);
            assertThat(error.path("type").asString()).isEqualTo("upstream_error");
            // a refused connection has no message of its own, so the message names the failure instead of reading
            // "null"
            assertThat(error.path("message").asString())
                    .startsWith("Provider fake unreachable: ")
                    .doesNotEndWith("null");
        }
    }

    /**
     * #116: a provider stream that breaks before DECK sent any event is a 502, not an empty 200. The break comes within
     * DEALER's first keep-alive interval, so DEALER hasn't sent its status either.
     */
    @Test
    void aProviderStreamThatBreaksBeforeItsFirstEventIsA502() throws Exception {
        ProviderStubs.trickles(STREAM_MODEL, Duration.ofSeconds(10));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final var chatResponse = executor.submit(
                    () -> Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)
            );
            Thread.sleep(BREAK_AFTER.toMillis());
            STACK.providerProxy().disable();
            try (var chat = chatResponse.get()) {
                assertThat(chat.status()).isEqualTo(502);
                assertThat(errorType(chat)).isEqualTo("upstream_error");
            }
        }
    }

    private static String errorType(final OpenedChat chat) throws Exception {
        return errorOf(chat).path("type").asString();
    }

    /**
     * The error body's {@code error} object. An error response carries this object as plain JSON, without the stream's
     * headers.
     */
    private static JsonNode errorOf(final OpenedChat chat) throws Exception {
        assertThat(chat.header("Content-Type")).startsWith("application/json");
        assertThat(chat.header("X-Dealer-Server")).isNull();
        return JSON.readTree(chat.remainingBody()).path("error");
    }
}
