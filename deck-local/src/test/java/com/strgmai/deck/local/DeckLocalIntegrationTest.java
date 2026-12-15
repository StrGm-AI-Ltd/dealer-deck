package com.strgmai.deck.local;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.local.service.LocalServer;
import com.strgmai.deck.repository.TestDatabase;
import com.strgmai.deck.repository.TestDatabaseConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The LOCAL DECK server, whole, over HTTP, with a stand-in board (WireMock) whose worker program answers as worker.yaml
 * says: its deployment's workers and profiles, a lease that starts a model on the board, and the lease ready once it
 * runs. Every response DECK gives is checked against the DECK document.
 */
@SpringBootTest(classes = DeckLocalApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "deck.server-name=boards", "deck.api-key=" + DeckLocalIntegrationTest.DECK_KEY, "deck.local.readiness-interval=20ms",
        "deck.local.load-timeout=10s", "deck.local.reconcile-interval=10m"})
@Import(TestDatabaseConfiguration.class)
class DeckLocalIntegrationTest {
    static final String DECK_KEY = "deck-key";
    private static final String WORKER_KEY = "the-worker-key";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    private static final String RUNNING = """
            {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen3-8b", "share": 1.0, "state": "running",
             "address": "192.0.2.11:20000", "failure": null, "createdAtMs": 1796774400000}""";

    @RegisterExtension
    static final WireMockExtension BOARD = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /** The deployment's settings, its one worker (the stand-in) and one profile, written once the stand-in has an address. */
    @DynamicPropertySource
    static void theBoardIsTheStandIn(final DynamicPropertyRegistry registry) throws IOException {
        final var deployment = Files.createTempDirectory("deck-local-deployment");
        final var workerKey = deployment.resolve("board-1.key");
        Files.writeString(workerKey, WORKER_KEY);
        Files.writeString(
                deployment.resolve("V1__deck_settings.sql"),
                "INSERT INTO deck.deck_settings (server_type, currency) VALUES ('LOCAL', 'USD');\n"
        );
        Files.writeString(deployment.resolve("V2__boards.sql"), """
                INSERT INTO deck.model_definition (id, name) VALUES ('019b0c30-0000-7000-8000-000000000301', 'Qwen3-8B');
                INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, upstream_model_name, engine, memory_bytes) VALUES (
                        '019b0c30-0001-7000-8000-000000000301',
                        'boards/qwen3-8b',
                        '019b0c30-0000-7000-8000-000000000301',
                        32768,
                        '{CODING}',
                        'qwen3-8b',
                        'LLAMA_CPP',
                        6442450944
                );
                INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million) SELECT id, timestamptz '2026-01-01 00:00:00+00', 0, 0, 0 FROM deck.model_profile;
                INSERT INTO deck.worker (id, name, address, key_ref, memory_bytes)
                VALUES ('019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1', 'board-1', '%s', '%s', 15032385536);
                INSERT INTO deck.worker_engine (worker_id, engine, key_ref)
                VALUES ('019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1', 'LLAMA_CPP', '%s');
                """.formatted(BOARD.baseUrl(), workerKey, deployment.resolve("inference.key")));
        registry.add("deck.deployment-migrations.locations", () -> "filesystem:" + deployment);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private LocalServer localServer;

    @BeforeAll
    static void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    private record Response(int status, String body) {
        JsonNode json() {
            return JSON.readTree(body);
        }
    }

    private Response send(
            final String method,
            final String path,
            final @Nullable String body
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + DECK_KEY);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        final var httpResponse = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString(UTF_8));
        final var response = new Response(httpResponse.statusCode(), httpResponse.body());
        ApiContract.DECK.assertResponse(
                method,
                path,
                response.status(),
                httpResponse.headers().firstValue("Content-Type").orElse(null),
                response.body().isEmpty() ? null : response.body()
        );
        return response;
    }

    @Test
    void aLeaseRunsItsModelOnTheBoardAndIsReadyOnceItHasLoaded() throws Exception {
        BOARD.stubFor(get("/instances").willReturn(okJson("{\"instances\": []}")));
        localServer.reconcile();
        BOARD.stubFor(
                put(urlPathMatching("/instances/[0-9a-f-]+"))
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                RUNNING.replace("\"running\"", "\"starting\"")
                                                        .replace("\"192.0.2.11:20000\"", "null")
                                        )
                        )
        );
        BOARD.stubFor(get(urlPathMatching("/instances/[0-9a-f-]+")).willReturn(okJson(RUNNING)));

        final var profiles = send("GET", "/model-profiles", null).json();
        assertThat(profiles.path("implementation").asString()).isEqualTo("local");
        assertThat(profiles.path("profiles").get(0).path("readiness").asString())
                .isEqualTo("unloaded");

        final var lease = send(
                "POST",
                "/leases",
                "{\"profileId\": \"boards/qwen3-8b\", \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(lease.status()).isEqualTo(201);
        assertThat(lease.json().path("state").asString()).isEqualTo("loading");
        final var leaseId = lease.json().path("id").asString();

        await()
                .atMost(Duration.ofSeconds(10))
                .until(
                        () -> "ready".equals(send("GET", "/leases/" + leaseId, null).json().path("state").asString())
                );
        BOARD.verify(putRequestedFor(urlPathMatching("/instances/[0-9a-f-]+"))
                .withHeader("Authorization", equalTo("Bearer " + WORKER_KEY))
                .withRequestBody(equalToJson("{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 32768, \"share\": 1.0}")));
        assertThat(
                send("GET", "/model-profiles", null)
                        .json()
                        .path("profiles")
                        .get(0)
                        .path("readiness")
                        .asString()
        )
                .isEqualTo("loaded");
    }
}
