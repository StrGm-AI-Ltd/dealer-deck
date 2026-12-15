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
import com.strgmai.openai.client.exception.OpenAiUnreachableException;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

/** A client of an OpenAI-compatible server, against a stand-in server: the request it sends, its events and its failures. */
class OpenAiChatClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String LABEL = "Provider nebius";
    private static final ModelName UPSTREAM_MODEL_NAME = new ModelName("Qwen/Qwen3-30B-A3B");
    private static final ModelName SERVED_MODEL_NAME = new ModelName("Qwen3-30B");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @RegisterExtension
    static final WireMockExtension SERVER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static OpenAiChatClient clientOf(final String baseUrl) {
        return new OpenAiChatClient(LABEL, URI.create(baseUrl), TIMEOUT, TIMEOUT, JSON);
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
                    assertThat(error.getMessage()).isEqualTo(LABEL + " error " + status);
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
                .isInstanceOf(OpenAiUnreachableException.class)
                .hasMessageStartingWith(LABEL + " unreachable: ");
    }
}
