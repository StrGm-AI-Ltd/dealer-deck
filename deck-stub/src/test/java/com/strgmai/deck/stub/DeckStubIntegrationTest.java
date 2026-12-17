package com.strgmai.deck.stub;

import com.strgmai.deck.repository.TestDatabaseConfiguration;
import org.springframework.context.annotation.Import;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.api.contract.ApiContract;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.json.JsonMapper;

/** The stub DECK server, whole, over HTTP, at a fast time factor: a lease and a streamed completion, checked against the DECK document. */
@SpringBootTest(classes = DeckStubApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deck.api-key=" + DeckStubIntegrationTest.DECK_KEY, "deck.time-factor=0.01"})
@Import(TestDatabaseConfiguration.class)
class DeckStubIntegrationTest {
    static final String DECK_KEY = "deck-key";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();

    @LocalServerPort
    private int port;

    private HttpResponse<String> send(
            final String method,
            final String path,
            final @Nullable String body,
            final String... headers
    ) throws IOException, InterruptedException {
        final var uri = URI.create("http://localhost:%s%s".formatted(port, path));
        final var request = HttpRequest.newBuilder(uri)
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + DECK_KEY);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        for (int headerIndex = 0; headerIndex < headers.length; headerIndex += 2) {
            request.header(headers[headerIndex], headers[headerIndex + 1]);
        }
        final var response = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString(UTF_8));
        ApiContract.DECK.assertResponse(
                method,
                path,
                response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(null),
                response.body().isEmpty() ? null : response.body()
        );
        return response;
    }

    @Test
    void aSessionLeasesAProfileAndStreamsACompletion() throws Exception {
        assertThat(JSON.readTree(send("GET", "/model-profiles", null).body()).path("profiles"))
                .hasSize(3);
        final var lease = send(
                "POST",
                "/leases",
                "{\"profileId\": \"small-a\", \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(lease.statusCode()).isEqualTo(201);
        final var leaseId = JSON.readTree(lease.body()).path("id").asString();
        final var completion = send("POST", "/v1/chat/completions",
                "{\"model\": \"small-a\", \"stream\": true, \"max_tokens\": 3, \"stream_options\": {\"include_usage\": true},"
                        + " \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}", "X-Lease-Id", leaseId);
        assertThat(completion.statusCode()).isEqualTo(200);
        assertThat(completion.body()).contains("\"usage\"").endsWith("data: [DONE]\n\n");
        final var state = JSON.readTree(send("GET", "/metrics/state", null).body());
        assertThat(state.path("workers").get(0).path("state").asString()).isEqualTo("leased");
        assertThat(state.path("leases").get(0).path("usage").path("completionTokens").asLong())
                .isEqualTo(3);
    }
}
