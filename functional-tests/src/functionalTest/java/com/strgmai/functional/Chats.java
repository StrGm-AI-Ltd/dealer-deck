package com.strgmai.functional;

import static java.lang.System.nanoTime;
import static java.net.http.HttpClient.Version.HTTP_1_1;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends chat completions to DEALER the way a client does. Each chat has its own HTTP client, so closing a chat drops
 * only that chat's connection.
 */
final class Chats {
    static final String AGENT_A = "agent-a";
    static final String AGENT_A_KEY = "key-agent-a-of-at-least-32-characters";
    /** agent-a's priority, lower than vip's, so vip can evict agent-a. */
    static final int AGENT_A_PRIORITY = 50;
    static final String VIP = "vip";
    static final String VIP_KEY = "key-vip-of-at-least-32-characters";
    static final int VIP_PRIORITY = 80;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    /** How long a request may wait for DEALER's response headers, which a queued request gets only once it's placed. */
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(60);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Chats() {}

    /** A streamed chat completion of {@code model}, with a short prompt. */
    static OpenedChat open(
            final String clientKey,
            final String sessionId,
            final String model,
            final boolean includeUsage,
            final int maxTokens
    ) throws IOException, InterruptedException {
        final var chatRequest = JSON.createObjectNode()
                .put("model", model)
                .put("stream", true)
                .put("max_tokens", maxTokens);
        chatRequest.putObject("stream_options").put("include_usage", includeUsage);
        chatRequest.putArray("messages")
                .addObject()
                .put("role", "user")
                .put("content", "Say hello.");
        return send(
                DealerDeckStack.stack().dealer().resolve("/v1/chat/completions"),
                clientKey,
                sessionId,
                chatRequest.toString()
        );
    }

    /** A chat completion request with any body, to DEALER's chat endpoint; a null key sends no Authorization header. */
    static OpenedChat send(
            final URI chatEndpoint,
            final @Nullable String clientKey,
            final String sessionId,
            final String body
    ) throws IOException, InterruptedException {
        final var httpClient = HttpClient.newBuilder()
                .version(HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        final var request = HttpRequest.newBuilder(chatEndpoint)
                .header("X-Session-Id", sessionId)
                .header("Content-Type", "application/json")
                .timeout(RESPONSE_TIMEOUT)
                .POST(BodyPublishers.ofString(body));
        if (clientKey != null) {
            // the wire format that this test checks
            request.header("Authorization", "Bearer " + clientKey);
        }
        final var sentAtNanos = nanoTime();
        return new OpenedChat(
                httpClient,
                httpClient.send(request.build(), BodyHandlers.ofInputStream()),
                sentAtNanos
        );
    }
}
