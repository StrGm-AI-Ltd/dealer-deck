package com.strgmai.openai.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.RATE_LIMITED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.REQUEST_REJECTED;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.UNAVAILABLE;
import static com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason.UNREADABLE;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.CHUNK;
import static com.strgmai.openai.client.model.OpenAiChatEvent.Kind.DONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException;
import com.strgmai.openai.client.exception.OpenAiErrorResponseException.Reason;
import com.strgmai.openai.client.exception.OpenAiStreamBrokeOffException;
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import com.strgmai.util.IdleTimeoutException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * A client of an OpenAI-compatible server, against a stand-in server: the request that it sends, its events and its
 * failures.
 */
@Tag("concurrency")
class OpenAiChatClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String LABEL = "Provider nebius";
    private static final ModelName UPSTREAM_MODEL_NAME = new ModelName("Qwen/Qwen3-30B-A3B");
    private static final ModelName SERVED_MODEL_NAME = new ModelName("Qwen3-30B");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    /** Four events of a completion, which a slow server sends one at a time. */
    private static final String FOUR_EVENTS =
            "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n".repeat(3) + "data: [DONE]\n\n";

    @RegisterExtension
    static final WireMockExtension SERVER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static OpenAiChatClient clientOf(final String baseUrl) {
        return new OpenAiChatClient(LABEL, URI.create(baseUrl), TIMEOUT, TIMEOUT, TIMEOUT, JSON);
    }

    /** A client of the stand-in server with an idle timeout and a cap on the whole chat. */
    private static OpenAiChatClient clientOf(
            final Duration idleTimeout,
            final Duration maxChatDuration
    ) {
        return new OpenAiChatClient(
                LABEL,
                URI.create(SERVER.baseUrl() + "/v1"),
                TIMEOUT,
                idleTimeout,
                maxChatDuration,
                JSON
        );
    }

    /** The stand-in server sends {@code FOUR_EVENTS} in {@code chunks} pieces, spread over {@code totalMillis}. */
    private static void answerSlowly(
            final int chunks,
            final int totalMillis
    ) {
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody(FOUR_EVENTS)
                .withChunkedDribbleDelay(chunks, totalMillis)));
    }

    /** Reads the stream to its end, and says how many events it had. */
    private static int eventsReadToTheEnd(final OpenAiChatStream stream) {
        int events = 0;
        while (stream.nextEvent() != null) {
            events++;
        }
        return events;
    }

    private static OpenAiChatStream openChatStream(final OpenAiChatClient client) {
        return client.openChatStream(
                "Bearer key",
                UPSTREAM_MODEL_NAME,
                SERVED_MODEL_NAME,
                ChatRequest.parse("{\"model\": \"auto\", \"messages\": [], \"temperature\": 0.2}", JSON)
        );
    }

    @Test
    void aChatAsksForTheServersModelAStreamAndItsUsageAndKeepsTheRequestsOtherFields() throws IOException {
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody("data: {\"model\":\"Qwen/Qwen3-30B-A3B\",\"choices\":[]}\n\ndata: [DONE]\n\n")));

        try (var stream = openChatStream(clientOf(SERVER.baseUrl() + "/v1"))) {
            final var chunk = stream.nextEvent();
            assertThat(chunk).isNotNull();
            assertThat(chunk.kind()).isEqualTo(CHUNK);
            assertThat(chunk.text()).contains("\"model\":\"Qwen3-30B\"");
            assertThat(stream.nextEvent()).isNotNull()
                    .satisfies(done -> assertThat(done.kind()).isEqualTo(DONE));
            assertThat(stream.nextEvent()).isNull();
        }
        SERVER.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer key"))
                .withRequestBody(equalToJson("{\"model\": \"Qwen/Qwen3-30B-A3B\", \"messages\": [], \"temperature\": 0.2, "
                        + "\"stream\": true, \"stream_options\": {\"include_usage\": true}}")));
    }

    @Test
    void aBaseUrlEndingInASlashReachesTheSamePath() throws IOException {
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse().withBody("data: [DONE]\n\n")));

        try (var stream = openChatStream(clientOf(SERVER.baseUrl() + "/v1/"))) {
            assertThat(stream.nextEvent()).isNotNull();
        }
    }

    @Test
    void anEmptyBodyIsAStreamThatEndsAtOnce() throws IOException {
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse().withStatus(200)));

        try (var stream = openChatStream(clientOf(SERVER.baseUrl() + "/v1"))) {
            assertThat(stream.nextEvent()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource({"429, RATE_LIMITED", "401, CREDENTIAL_REJECTED", "403, CREDENTIAL_REJECTED", "400, REQUEST_REJECTED",
            "404, REQUEST_REJECTED", "422, REQUEST_REJECTED", "500, UNAVAILABLE", "503, UNAVAILABLE", "599, UNAVAILABLE"})
    void anErrorStatusSaysWhatItMeansWithTheServersBodyAndRetryAfter(final int status, final Reason reason) {
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withStatus(status)
                .withHeader("Retry-After", "7")
                .withBody("{\"error\": {\"message\": \"no\"}}")));

        assertThatThrownBy(() -> openChatStream(clientOf(SERVER.baseUrl() + "/v1")))
                .isInstanceOfSatisfying(OpenAiErrorResponseException.class, error -> {
                    assertThat(error.reason()).isEqualTo(reason);
                    assertThat(error.getMessage())
                            .isEqualTo("%s error %s".formatted(LABEL, status));
                    assertThat(error.errorBody()).isEqualTo("{\"error\": {\"message\": \"no\"}}");
                    assertThat(error.retryAfter()).isEqualTo("7");
                    assertThat(error.getCause()).isNull();
                });
    }

    /** The server's error is reported as unreadable, and keeps the read's failure as its cause. */
    @Test
    void anErrorWhoseBodyBreaksOffIsUnreadableWithTheReadsFailureAsItsCause() {
        // the body promises more than it sends, then the connection closes
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withStatus(503)
                .withHeader("Content-Length", "1000")
                .withBody("{\"error\": ")));

        assertThatThrownBy(() -> openChatStream(clientOf(SERVER.baseUrl() + "/v1")))
                .isInstanceOfSatisfying(OpenAiErrorResponseException.class, error -> {
                    assertThat(error.reason()).isEqualTo(UNREADABLE);
                    assertThat(error.getMessage()).isEqualTo(LABEL + " error 503");
                    assertThat(error.errorBody()).isEmpty();
                    assertThat(error.retryAfter()).isNull();
                    assertThat(error.getCause()).isInstanceOf(IOException.class);
                });
    }

    @Test
    void aServerNobodyListensOnIsUnreachable() throws IOException {
        final int freePort;
        try (var socket = new ServerSocket(0)) {
            freePort = socket.getLocalPort();
        }

        assertThatThrownBy(() -> openChatStream(clientOf("http://localhost:" + freePort + "/v1")))
                .isInstanceOfSatisfying(
                        OpenAiUnreachableException.class,
                        unreachable -> assertThat(unreachable.timedOut()).isFalse()
                )
                .hasMessageStartingWith(LABEL + " unreachable: ");
    }

    /**
     * An answer that doesn't start before the chat's cap is a timeout. DECK distinguishes a timeout from a refused
     * connection.
     */
    @Test
    void anAnswerThatDoesntStartBeforeTheCapTimesOut() {
        final var chatCap = Duration.ofSeconds(1);
        // far after the cap, so a cap that a busy machine runs late still comes first (#539)
        final var answerStart = chatCap.plusSeconds(9);
        SERVER.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody(FOUR_EVENTS)
                .withFixedDelay((int) answerStart.toMillis())));

        final var impatientClient = clientOf(Duration.ofSeconds(2), chatCap);

        assertThatThrownBy(() -> openChatStream(impatientClient))
                .isInstanceOfSatisfying(
                        OpenAiUnreachableException.class,
                        unreachable -> assertThat(unreachable.timedOut()).isTrue()
                );
    }

    /**
     * #426: an answer that keeps sending a piece every 500 ms outlasts the idle timeout, although the whole answer
     * takes 2 seconds longer than the timeout. A piece that comes up to 5 seconds late still comes in time (#539).
     */
    @Test
    void anAnswerThatKeepsSendingOutlastsTheIdleTimeout() throws IOException {
        final var pieceGap = Duration.ofMillis(500);
        // room for a late piece; working code fails only if a piece is later than this
        final var idleTimeout = pieceGap.plusSeconds(5);
        // longer than the idle timeout, so a timeout that never restarts fails the test
        final var answerDuration = idleTimeout.plusSeconds(2);
        final var pieces = (int) answerDuration.dividedBy(pieceGap);
        answerSlowly(pieces, (int) answerDuration.toMillis());

        try (var stream = openChatStream(clientOf(idleTimeout, answerDuration.plusSeconds(20)))) {
            assertThat(eventsReadToTheEnd(stream)).isEqualTo(4);
        }
    }

    /**
     * #426: an answer that sends nothing for longer than the idle timeout is cut off, and says so. Its pieces come 6
     * seconds apart, the first one 6 seconds after the request. So an idle timeout of 1 second that a busy machine runs
     * late still comes first. The cap is longer than the whole answer, so it can't end the answer first (#539).
     */
    @Test
    void anAnswerThatGoesSilentIsCutOffAfterTheIdleTimeout() throws IOException {
        final var idleTimeout = Duration.ofSeconds(1);
        final var answerDuration = Duration.ofSeconds(12);
        answerSlowly(2, (int) answerDuration.toMillis());

        try (var stream = openChatStream(clientOf(idleTimeout, answerDuration.plusSeconds(20)))) {
            assertThatThrownBy(() -> eventsReadToTheEnd(stream))
                    .isInstanceOf(OpenAiStreamBrokeOffException.class)
                    .hasMessage(LABEL + " sent nothing for 1 s")
                    .hasCauseInstanceOf(IdleTimeoutException.class);
        }
    }

    /**
     * #426: a chat is cut off when it runs past its cap, even while the answer keeps sending. The answer's headers come
     * with its first piece, after a second, and then a piece comes each second. The idle timeout is longer than the
     * whole answer, so only the cap can end it. A timer runs the cap, and a busy machine can run that timer late
     * (#535). So the answer runs far past the cap, and a late cut-off still lands inside the answer.
     */
    @Test
    void aChatThatRunsPastItsCapIsCutOff() throws IOException {
        final var chatCap = Duration.ofSeconds(4);
        final var answerDuration = Duration.ofSeconds(40);
        final var idleTimeout = answerDuration.plusSeconds(20);
        answerSlowly((int) answerDuration.toSeconds(), (int) answerDuration.toMillis());

        try (var stream = openChatStream(clientOf(idleTimeout, chatCap))) {
            assertThatThrownBy(() -> eventsReadToTheEnd(stream))
                    .isInstanceOf(OpenAiStreamBrokeOffException.class)
                    .hasMessage(LABEL + "'s stream broke off");
        }
    }
}
