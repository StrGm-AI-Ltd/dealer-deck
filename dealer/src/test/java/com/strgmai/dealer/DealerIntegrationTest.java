package com.strgmai.dealer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static java.lang.System.nanoTime;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.dealer.repository.TestDatabaseConfiguration;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * DEALER, whole, over HTTP, with a stand-in DECK server (WireMock): its API, its errors, and how it relays a DECK
 * stream. The test checks both sides of the contract. Every response that DEALER gives is checked against the DEALER
 * document. Every request that DEALER sends DECK is checked against the DECK document.
 */
@SpringBootTest(classes = DealerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "dealer.timers.keep-alive-seconds=1", "dealer.timers.tick-millis=100", "dealer.timers.deck-refresh-millis=200",
        "dealer.timers.min-lease-seconds=1", "dealer.timers.idle-seconds=60",
        // no key has a default (#413)
        "dealer.metrics-key=" + DealerIntegrationTest.METRICS_KEY,
        "dealer.clients[0].name=agent-a",
        "dealer.clients[0].key=" + DealerIntegrationTest.AGENT_A_KEY,
        "dealer.clients[0].priority=50",
        "dealer.clients[0].external-routing=true"})
@Import(TestDatabaseConfiguration.class)
// the context's DEALER keeps refreshing its DECK servers on a timer. The context is closed after the class, so DEALER
// can't call the WireMock that stops with the class. DEALER can't write its log lines into the next test class's output
// either
@DirtiesContext
@Tag("concurrency")
class DealerIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    static final String AGENT_A_KEY = "key-agent-a-of-at-least-32-characters";
    static final String METRICS_KEY = "metrics-key-of-at-least-32-characters";
    private static final String DECK_KEY = "deck-key-of-at-least-32-characters";
    private static final String PROFILES = """
            {"server": "stub", "implementation": "stub", "profiles": [
              {"id": "small-a", "model": "stub/small-a", "provider": null, "contextWindow": 32768, "quantization": null, "readiness": "loaded",
               "loadingTimeMs": null, "limitations": {"leaseReductions": []},
               "prices": {"inputPerMTok": 0, "cachedInputPerMTok": 0, "outputPerMTok": 0}, "maxLeases": null, "activeLeases": 0, "speeds": []}]}""";
    private static final String LEASE = """
            {"id": "lease-1", "profileId": "small-a", "sessionRef": "agent-a/s-1", "state": "ready", "createdAtMs": 1000, "readyAtMs": 2000,
             "usage": {"promptTokens": 0, "cachedTokens": 0, "completionTokens": 0, "estimated": false}}""";
    /** DECK's answer to a lease call that other leases block: the request waits in DEALER's queue. */
    private static final String LEASE_BLOCKED = """
            {"error": {"message": "Profile small-a is blocked by active leases",
                       "type": "lease_conflict", "code": null, "param": null},
             "blockers": ["lease-0"]}""";
    private static final String CHUNK = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub/small-a\"," + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";

    @RegisterExtension
    static final WireMockExtension DECK = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void theDeckServerIsTheStandIn(final DynamicPropertyRegistry registry) {
        registry.add("dealer.servers[0].name", () -> "stub");
        registry.add("dealer.servers[0].url", DECK::baseUrl);
        registry.add("dealer.servers[0].egress", () -> "local");
        registry.add("dealer.servers[0].key", () -> DECK_KEY);
    }

    @LocalServerPort
    private int port;

    private record Response(
            int status,
            @Nullable String contentType,
            String body,
            HttpHeaders headers
    ) {
        JsonNode json() {
            return JSON.readTree(body);
        }

        JsonNode error() {
            return json().path("error");
        }
    }

    @BeforeEach
    void theDeckServerOffersAProfileAndLeases() throws Exception {
        DECK.stubFor(get("/model-profiles").willReturn(okJson(PROFILES)));
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(LEASE)
                        )
        );
        DECK.stubFor(get(urlPathMatching("/leases/.*")).willReturn(okJson(LEASE)));
        DECK.stubFor(delete(urlPathMatching("/leases/.*")).willReturn(aResponse().withStatus(204)));
        // DEALER refreshes its DECK servers on a timer. A refresh can run between two tests, while the stand-in has no
        // stubs. Such a refresh marks the server unreachable but keeps its profiles. So the profiles alone don't show a
        // refresh since the stubs were added (#455)
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(send("GET", "/v1/models", AGENT_A_KEY, null).body()).contains("\"small-a\"");
            assertThat(deckServerReachable()).isTrue();
        });
    }

    /** Whether DEALER's state reports its one DECK server reachable. */
    private boolean deckServerReachable() throws IOException, InterruptedException {
        return send("GET", "/metrics/state", METRICS_KEY, null).json()
                .path("servers")
                .get(0)
                .path("reachable")
                .asBoolean();
    }

    /**
     * The consumer's side of the contract: every request that DEALER sent DECK is one that the DECK document allows.
     */
    @AfterEach
    void everyRequestToDeckFollowsTheContract() {
        DECK.getAllServeEvents().forEach(served -> {
            final var request = served.getRequest();
            final var headers = new LinkedHashMap<String, String>();
            request.getHeaders()
                    .all()
                    .forEach(header -> headers.put(header.key(), header.firstValue()));
            final var body = request.getBodyAsString();
            ApiContract.DECK.assertRequest(
                    request.getMethod().getName(),
                    request.getUrl(),
                    headers,
                    body.isEmpty() ? null : body
            );
        });
    }

    private Response send(
            final String method,
            final String path,
            final @Nullable String key,
            final @Nullable String body,
            final String... headers
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        if (key != null) {
            request.header("Authorization", "Bearer " + key);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        for (int headerIndex = 0; headerIndex < headers.length; headerIndex += 2) {
            request.header(headers[headerIndex], headers[headerIndex + 1]);
        }
        final var httpResponse = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString(UTF_8));
        final var response = new Response(
                httpResponse.statusCode(),
                httpResponse.headers().firstValue("Content-Type").orElse(null),
                httpResponse.body(),
                httpResponse.headers()
        );
        // a path with a dot segment is none of the document's paths (#530)
        final var documentedPath = (path.startsWith("/v1/") || path.startsWith("/metrics/"))
                && !path.contains("/..");
        if (documentedPath) {
            ApiContract.DEALER.assertResponse(
                    method,
                    path,
                    response.status(),
                    response.contentType(),
                    response.body().isEmpty() ? null : response.body()
            );
        }
        return response;
    }

    private static String newSessionId() {
        return "s-" + nanoTime();
    }

    private Response chat(
            final String body,
            final String... headers
    ) throws IOException, InterruptedException {
        return send("POST", "/v1/chat/completions", AGENT_A_KEY, body, headers);
    }

    private Response chatFor(final String model) throws IOException, InterruptedException {
        return chat(
                "{\"model\": \"" + model + "\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                "X-Session-Id",
                newSessionId()
        );
    }

    private static void deckChatAnswers(final ResponseDefinitionBuilder response) {
        DECK.stubFor(post("/v1/chat/completions").willReturn(response));
    }

    private static ResponseDefinitionBuilder events(final String body) {
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(body);
    }

    @Test
    void theModelsAreTheVirtualTiersThenEveryProfile() throws Exception {
        final var models = send("GET", "/v1/models", AGENT_A_KEY, null).json().path("data");
        assertThat(models.get(0).path("id").asString()).isEqualTo("auto-32k");
        assertThat(models.get(0).path("virtual").asBoolean()).isTrue();
        assertThat(models.get(0).path("deck_server").isNull()).isTrue();
        assertThat(models.get(3).path("id").asString()).isEqualTo("small-a");
        assertThat(models.get(3).path("deck_server").asString()).isEqualTo("stub");
    }

    @Test
    void theStateIsForTheMetricsKeyAndTheClients() throws Exception {
        final var state = send("GET", "/metrics/state", METRICS_KEY, null);
        assertThat(state.status()).isEqualTo(200);
        assertThat(state.json().path("servers").get(0).path("reachable").asBoolean()).isTrue();
        assertThat(state.json().path("servers").get(0).path("profiles").asInt()).isEqualTo(1);
        assertThat(send("GET", "/metrics/state", AGENT_A_KEY, null).status()).isEqualTo(200);
    }

    @Test
    void aRequestWithoutAValidKeyIsUnauthorized() throws Exception {
        final var withoutKey = send("GET", "/v1/models", null, null);
        assertThat(withoutKey.status()).isEqualTo(401);
        assertThat(withoutKey.contentType()).startsWith("application/json");
        assertThat(withoutKey.error().path("type").asString()).isEqualTo("authentication_error");
        assertThat(send("GET", "/v1/models", METRICS_KEY, null).status())
                .as("the metrics key reads /metrics only")
                .isEqualTo(401);
        assertThat(send("GET", "/actuator/health", null, null).status()).isEqualTo(200);
        // the documents and Swagger UI need no key: whatever they answer, the answer isn't a 401
        final var openPaths = List.of(
                "/openapi/dealer.yaml",
                "/swagger-ui.html",
                "/swagger-ui/index.html",
                "/v3/api-docs",
                "/v3/api-docs.yaml"
        );
        assertThat(openPaths).allSatisfy(path -> {
            final var status = send("GET", path, null, null).status();
            assertThat(status).as(path).isNotEqualTo(401);
        });
    }

    /** A path that isn't plain, or only starts with an open path's text, still needs a client's key (#530). */
    @Test
    void aPathThatIsntPlainNeedsAKey() throws Exception {
        final var notPlainPaths = List.of(
                "/actuator/health/../../v1/models",
                "/openapi/../v1/models",
                "/actuatorx",
                "/error"
        );
        assertThat(notPlainPaths).allSatisfy(path -> {
            final var status = send("GET", path, null, null).status();
            assertThat(status).as(path).isEqualTo(401);
        });
        assertThat(send("GET", "/metrics/../v1/models", METRICS_KEY, null).status())
                .as("the metrics key reads /metrics only, not a path that isn't plain")
                .isEqualTo(401);
    }

    @Test
    void aCompletionIsRelayedFromTheLeasesDeckServer() throws Exception {
        deckChatAnswers(events(CHUNK + DONE));
        final var response = chatFor("small-a");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Dealer-Server")).hasValue("stub");
        assertThat(response.headers().firstValue("X-Dealer-Profile")).hasValue("small-a");
        assertThat(response.body()).isEqualTo(CHUNK + DONE);
        final var prioritized = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                newSessionId(),
                "X-Request-Priority",
                "70"
        );
        assertThat(prioritized.status()).isEqualTo(200);
        DECK.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer " + DECK_KEY))
                .withHeader("X-Lease-Id", equalTo("lease-1"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("stub/small-a")))
                .withRequestBody(matchingJsonPath("$.stream_options.include_usage", equalTo("true"))));
    }

    /**
     * A client that leaves while its request waits in the queue (#463, D431). DECK refuses every lease, so the request
     * waits. The client reads the first keep-alive, which came without placement headers, and closes its connection.
     * DEALER's next write fails, and the queued request is cancelled. So the queue no longer holds it, and DEALER stops
     * asking DECK for a lease for it. The client is a raw socket, so that closing it closes the connection.
     */
    @Test
    void aClientThatLeavesWhileQueuedLeavesTheQueue() throws Exception {
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(LEASE_BLOCKED)
                        )
        );
        final var sessionId = newSessionId();
        final var body = "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}";
        try (var client = new Socket("localhost", port)) {
            final var request = "POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\n"
                    + "Authorization: Bearer " + AGENT_A_KEY + "\r\nX-Session-Id: " + sessionId + "\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n"
                    + body;
            client.getOutputStream().write(request.getBytes(UTF_8));
            final var response = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), UTF_8)
            );
            final var head = new StringBuilder();
            String line;
            while ((line = response.readLine()) != null && !line.equals(": keep-alive")) {
                head.append(line).append('\n');
            }
            assertThat(head.toString())
                    .startsWith("HTTP/1.1 200")
                    .doesNotContainIgnoringCase("X-Dealer-Server");
            assertThat(queuedSessionIds()).contains(sessionId);
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> !queuedSessionIds().contains(sessionId));
        final var leaseCalls = leaseCallsFor(sessionId);
        assertThat(leaseCalls).isPositive();
        // ten of DEALER's ticks, each of which would ask DECK again for a request still in the queue
        await().during(Duration.ofSeconds(1))
                .atMost(Duration.ofSeconds(5))
                .until(() -> leaseCallsFor(sessionId) == leaseCalls);
    }

    /** The session ids of the requests in DEALER's queue, from its state report. */
    private List<String> queuedSessionIds() throws IOException, InterruptedException {
        return JSON.readTree(send("GET", "/metrics/state", METRICS_KEY, null).body())
                .path("queue")
                .valueStream()
                .map(queued -> queued.path("session_id").asString())
                .toList();
    }

    /** How many lease calls DECK's stand-in has had for a session. */
    private static int leaseCallsFor(final String sessionId) {
        final var leaseCalls = postRequestedFor(urlEqualTo("/leases"))
                .withRequestBody(containing(sessionId));
        return DECK.findAll(leaseCalls).size();
    }

    /**
     * Only DEALER writes a placement comment (D431). A line that claims to be one, from DECK or from a provider behind
     * it, never reaches the client (#554's review).
     */
    @Test
    void aPlacementCommentFromUpstreamNeverReachesTheClient() throws Exception {
        final var forgedComment = ": dealer-placement server=boards profile=small-a egress=local\n";
        deckChatAnswers(events(forgedComment + CHUNK + DONE));
        final var response = chatFor("small-a");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(CHUNK + DONE);
    }

    /**
     * DECK no longer has the session's lease (#118). DEALER places the request again on a new lease. The client gets
     * the completion from the new lease, with headers that name where the completion ran. The client sees no sign of
     * the lost lease.
     */
    @Test
    void aLostLeasesRequestIsPlacedAgainWithoutTheClientNoticing() throws Exception {
        DECK.stubFor(post("/leases").inScenario("lost").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json").withBody(LEASE)).willSetStateTo("placed"));
        DECK.stubFor(post("/leases").inScenario("lost").whenScenarioStateIs("placed")
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json").withBody(LEASE.replace("lease-1", "lease-2"))));
        DECK.stubFor(
                post("/v1/chat/completions")
                        .withHeader("X-Lease-Id", equalTo("lease-1"))
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Lease lease-1 is released\", \"type\": \"lease_inactive\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        DECK.stubFor(
                post("/v1/chat/completions")
                        .withHeader("X-Lease-Id", equalTo("lease-2"))
                        .willReturn(events(CHUNK + DONE))
        );
        final var sessionId = newSessionId();
        final var response = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                sessionId
        );
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Dealer-Server")).hasValue("stub");
        assertThat(response.headers().firstValue("X-Dealer-Profile")).hasValue("small-a");
        assertThat(response.headers().firstValue("X-Dealer-Egress")).hasValue("local");
        assertThat(response.body()).isEqualTo(CHUNK + DONE);
        // the request ends on its lease just after its last bytes are written
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            final var session = sessionState(sessionId);
            assertThat(session.path("lease_id").asString()).isEqualTo("lease-2");
            assertThat(session.path("lease_state").asString()).isEqualTo("ready");
            assertThat(session.path("requests").asInt()).isEqualTo(1);
            assertThat(session.path("in_flight").asInt()).isZero();
        });
        DECK.verify(2, postRequestedFor(urlEqualTo("/leases")));
    }

    /** A session in DEALER's state report. */
    private JsonNode sessionState(final String sessionId) throws IOException, InterruptedException {
        return JSON.readTree(send("GET", "/metrics/state", METRICS_KEY, null).body())
                .path("sessions")
                .valueStream()
                .filter(candidate -> candidate.path("session_id").asString().equals(sessionId))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void aChatRequestThatIsntValidIsRejected() throws Exception {
        final var session = newSessionId();
        assertThat(chat("{", "X-Session-Id", session).error().path("message").asString())
                .isEqualTo("The request body isn't valid JSON");
        assertThat(
                chat(
                        "{\"model\": \"small-a\", \"stream\": false, \"messages\": []}",
                        "X-Session-Id",
                        session
                )
                        .error()
                        .path("message")
                        .asString()
        )
                .startsWith("DEALER streams only");
        final var invalidSessionId = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                " "
        );
        assertThat(invalidSessionId.status()).isEqualTo(400);
        assertThat(invalidSessionId.error().path("message").asString())
                .isEqualTo("Invalid header X-Session-Id");
        assertThat(invalidSessionId.headers().firstValue("X-Session-Id")).isEmpty();
        final var badPriority = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                session,
                "X-Request-Priority",
                "101"
        );
        assertThat(badPriority.status()).isEqualTo(400);
        assertThat(badPriority.error().path("param").asString()).isEqualTo("X-Request-Priority");
        assertThat(
                chat(
                        "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                        "X-Session-Id",
                        session,
                        "X-Request-Priority",
                        "high"
                )
                        .status()
        )
                .isEqualTo(400);
        assertThat(
                chat("{\"stream\": true, \"messages\": []}", "X-Session-Id", session)
                        .error()
                        .path("message")
                        .asString()
        )
                .isEqualTo("Missing \"model\"");
    }

    @Test
    void aModelThatNoProfileServesIsNotFound() throws Exception {
        final var response = chatFor("no-such-model");
        assertThat(response.status()).isEqualTo(404);
        assertThat(response.error().path("type").asString()).isEqualTo("model_not_found");
        assertThat(response.headers().firstValue("X-Session-Id")).isEmpty();
    }

    /**
     * A request without {@code X-Session-Id} gets a session of DEALER's own, whose id the answer returns: DEALER's
     * prefix and a UUID v7. Two such requests get two sessions, and the client continues one by sending its id (D435).
     */
    @Test
    void aRequestWithoutASessionIdGetsASessionOfItsOwn() throws Exception {
        deckChatAnswers(events(CHUNK + DONE));
        final var body = "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}";
        final var first = chat(body);
        final var second = chat(body);
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body()).isEqualTo(CHUNK + DONE);
        final var firstSessionId = first.headers().firstValue("X-Session-Id").orElseThrow();
        final var secondSessionId = second.headers().firstValue("X-Session-Id").orElseThrow();
        assertThat(firstSessionId).startsWith("dealer-");
        final var firstUuid = UUID.fromString(firstSessionId.substring("dealer-".length()));
        assertThat(firstUuid.version()).isEqualTo(7);
        assertThat(secondSessionId).isNotEqualTo(firstSessionId);
        final var continued = chat(body, "X-Session-Id", firstSessionId);
        assertThat(continued.headers().firstValue("X-Session-Id")).hasValue(firstSessionId);
        assertThat(sessionState(firstSessionId).path("requests").asInt()).isEqualTo(2);
    }

    /** A request that names its session gets its own id back (D435). */
    @Test
    void aRequestThatNamesItsSessionGetsItsIdBack() throws Exception {
        deckChatAnswers(events(CHUNK + DONE));
        final var sessionId = newSessionId();
        final var response = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                sessionId
        );
        assertThat(response.headers().firstValue("X-Session-Id")).hasValue(sessionId);
    }

    /** DECK's refusal reaches the client with DECK's status and body, as plain JSON, without the stream's headers. */
    @Test
    void decksRefusalIsPassedOn() throws Exception {
        final var deckErrorBody = "{\"error\": {\"message\": \"Rate limit reached\", \"type\": \"rate_limit\"}}";
        deckChatAnswers(
                aResponse()
                        .withStatus(429)
                        .withHeader("Content-Type", "application/json")
                        .withBody(deckErrorBody)
        );
        final var sessionId = newSessionId();
        final var response = chat(
                "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}",
                "X-Session-Id",
                sessionId
        );
        assertThat(response.status()).isEqualTo(429);
        assertThat(response.contentType()).startsWith("application/json");
        assertThat(response.headers().firstValue("X-Dealer-Server")).isEmpty();
        assertThat(response.headers().firstValue("X-Session-Id"))
                .as("the handler clears the stream's headers, but keeps the session's id (#606)")
                .hasValue(sessionId);
        assertThat(response.body()).isEqualTo(deckErrorBody);
    }

    /**
     * #116: a DECK answer without events is a completion that never came. The client gets a 502, before anything was
     * sent.
     */
    @Test
    void aDeckAnswerWithoutEventsIsA502() throws Exception {
        deckChatAnswers(events(""));
        final var response = chatFor("small-a");
        assertThat(response.status()).isEqualTo(502);
        assertThat(response.error().path("message").asString())
                .isEqualTo("DECK server stub's stream ended before the completion did");
    }

    /** #116: a DECK stream that ends without [DONE] after an event ends with DEALER's error event. */
    @Test
    void aDeckStreamThatEndsEarlyEndsWithAnErrorEvent() throws Exception {
        deckChatAnswers(events(CHUNK));
        final var response = chatFor("small-a");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body())
                .startsWith(CHUNK)
                .contains("\"type\":\"server_error\"")
                .doesNotContain("[DONE]");
    }

    /**
     * While DECK is silent, DEALER keeps the stream alive with comments, which SSE clients ignore. DECK stays silent
     * for 6 seconds. DEALER's keep-alive interval is 1 second, so a keep-alive comment comes first, even when a busy
     * machine runs the request's thread late (#539).
     */
    @Test
    void aSilentDeckGetsKeepAliveComments() throws Exception {
        final var deckSilence = Duration.ofSeconds(6);
        deckChatAnswers(events(CHUNK + DONE).withFixedDelay((int) deckSilence.toMillis()));
        final var response = chatFor("small-a");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).startsWith(": keep-alive\n\n").endsWith(CHUNK + DONE);
    }

    @Test
    void springMvcsOwnErrorsHaveTheDocumentedBody() throws Exception {
        final var unknownPath = send("GET", "/no-such-path", AGENT_A_KEY, null);
        assertThat(unknownPath.status()).isEqualTo(404);
        assertThat(unknownPath.error().path("message").asString())
                .isEqualTo("Unknown path: /no-such-path");
        final var wrongMethod = send("PUT", "/no-such-path", AGENT_A_KEY, null);
        assertThat(wrongMethod.error().path("type").asString())
                .isIn("not_found", "invalid_request_error");
    }
}
