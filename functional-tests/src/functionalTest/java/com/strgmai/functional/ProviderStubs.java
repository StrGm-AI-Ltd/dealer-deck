package com.strgmai.functional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static java.util.stream.Collectors.joining;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import java.time.Duration;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/** WireMock stubs of the provider's chat completions endpoint, one upstream model at a time. */
final class ProviderStubs {
    /** The usage that every streamed completion reports. */
    static final long PROMPT_TOKENS = 1000;
    static final long CACHED_TOKENS = 200;
    static final long COMPLETION_TOKENS = 500;
    static final String CHAT_COMPLETIONS = "/v1/chat/completions";
    /** How many pieces a trickled completion is sent in: about ten bytes each. */
    private static final int TRICKLE_PIECES = 80;

    private ProviderStubs() {}

    /**
     * The model streams a completion of {@code contentChunks} chunks, its bytes spread evenly over {@code duration}.
     */
    static void streams(final String model, final int contentChunks, final Duration duration) {
        register(
                model,
                streamedCompletion(contentChunks)
                        .withChunkedDribbleDelay(contentChunks + 3, (int) duration.toMillis())
        );
    }

    /** The model answers only after {@code silence}, then sends a short completion at once. */
    static void streamsAfter(final String model, final Duration silence) {
        register(model, streamedCompletion(3).withFixedDelay((int) silence.toMillis()));
    }

    /** The model answers with an error status. */
    static void answersWith(
            final String model,
            final int status,
            final String body,
            final @Nullable String retryAfter
    ) {
        final var response = aResponse()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body);
        register(
                model,
                retryAfter == null ? response : response.withHeader("Retry-After", retryAfter)
        );
    }

    /**
     * The model answers 200 at once, then sends its completion slowly, in pieces of about ten bytes. So no whole event
     * arrives for a second or two. This delay is long enough to break the stream before its first event.
     */
    static void trickles(final String model, final Duration duration) {
        register(
                model,
                streamedCompletion(3)
                        .withChunkedDribbleDelay(TRICKLE_PIECES, (int) duration.toMillis())
        );
    }

    private static void register(final String model, final ResponseDefinitionBuilder response) {
        DealerDeckStack.stack().provider().register(post(urlEqualTo(CHAT_COMPLETIONS))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model)))
                .willReturn(response));
    }

    private static ResponseDefinitionBuilder streamedCompletion(final int contentChunks) {
        final var contentEvents = IntStream.range(0, contentChunks)
                .mapToObj(chunkIndex -> event("{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"t"
                        + chunkIndex + " \"},\"finish_reason\":null}]}"))
                .collect(joining());
        final var finish = event(
                "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}"
        );
        final var usage = event(
                """
                {"id":"c1","object":"chat.completion.chunk","choices":[],\
                "usage":{"prompt_tokens":%s,"completion_tokens":%s,"total_tokens":%s,\
                "prompt_tokens_details":{"cached_tokens":%s}}}\
                """.formatted(
                        PROMPT_TOKENS,
                        COMPLETION_TOKENS,
                        PROMPT_TOKENS + COMPLETION_TOKENS,
                        CACHED_TOKENS
                )
        );
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(contentEvents + finish + usage + event("[DONE]"));
    }

    private static String event(final String data) {
        return "data: " + data + "\n\n";
    }
}
