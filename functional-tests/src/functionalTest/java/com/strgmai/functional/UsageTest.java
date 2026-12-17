package com.strgmai.functional;

import static com.strgmai.functional.Chats.AGENT_A;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.FAKE;
import static com.strgmai.functional.DealerDeckStack.PROVIDER_CREDENTIAL;
import static com.strgmai.functional.DealerDeckStack.STREAM_MODEL;
import static com.strgmai.functional.ProviderStubs.CACHED_TOKENS;
import static com.strgmai.functional.ProviderStubs.CHAT_COMPLETIONS;
import static com.strgmai.functional.ProviderStubs.COMPLETION_TOKENS;
import static com.strgmai.functional.ProviderStubs.PROMPT_TOKENS;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * DEALER always asks DECK for usage and counts it in the session's totals; the client gets the usage chunk only when
 * it asks for it ({@code stream_options.include_usage}).
 */
class UsageTest extends FunctionalTest {
    private static final String STREAM_PROFILE = "%s/%s".formatted(FAKE, STREAM_MODEL);

    @Test
    void aClientThatAsksForUsageGetsTheProvidersUsage() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        final var sessionId = newSessionId();
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, true, 50)) {
            final var usageChunks = chat.remainingDataEvents().stream()
                    .filter(ArrivedEvent::usageOnly)
                    .toList();
            assertThat(usageChunks).hasSize(1);
            final var usage = usageChunks.getFirst().json().path("usage");
            assertThat(usage.path("prompt_tokens").asLong()).isEqualTo(PROMPT_TOKENS);
            assertThat(usage.path("prompt_tokens_details").path("cached_tokens").asLong())
                    .isEqualTo(CACHED_TOKENS);
            assertThat(usage.path("completion_tokens").asLong()).isEqualTo(COMPLETION_TOKENS);
        }
        awaitTheSessionCounted(sessionId);
    }

    @Test
    void aClientThatDoesntAskForUsageGetsNoUsageChunkButDealerStillCountsIt() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        final var sessionId = newSessionId();
        try (var chat = Chats.open(AGENT_A_KEY, sessionId, STREAM_PROFILE, false, 50)) {
            final var dataEvents = chat.remainingDataEvents();
            assertThat(dataEvents).noneMatch(ArrivedEvent::usageOnly);
            assertThat(dataEvents.getLast().done()).isTrue();
        }
        awaitTheSessionCounted(sessionId);
    }

    @Test
    void deckAsksTheProviderForUsageWithTheCredentialDealerForwards() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(300));
        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.remainingDataEvents().getLast().done()).isTrue();
        }
        STACK.provider().verifyThat(postRequestedFor(urlEqualTo(CHAT_COMPLETIONS))
                .withHeader("Authorization", equalTo("Bearer " + PROVIDER_CREDENTIAL))
                .withRequestBody(matchingJsonPath("$.model", equalTo(STREAM_MODEL)))
                .withRequestBody(matchingJsonPath("$.stream_options.include_usage", equalTo("true"))));
    }

    /** The relay ends the request just after its last event, so the totals may lag the client by a moment. */
    private static void awaitTheSessionCounted(final String sessionId) {
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            final var session = DealerState.session(AGENT_A, sessionId);
            assertThat(session.path("prompt_tokens").asLong()).isEqualTo(PROMPT_TOKENS);
            assertThat(session.path("cached_tokens").asLong()).isEqualTo(CACHED_TOKENS);
            assertThat(session.path("completion_tokens").asLong()).isEqualTo(COMPLETION_TOKENS);
        });
    }
}
