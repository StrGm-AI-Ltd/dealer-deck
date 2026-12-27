package com.strgmai.dealer.ui.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.dealer.api.model.ServerType.LOCAL;
import static com.strgmai.dealer.api.model.SessionLeaseState.NONE;
import static com.strgmai.dealer.api.model.SessionLeaseState.READY;
import static java.lang.System.nanoTime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.dealer.ui.config.UiProperties;
import com.strgmai.dealer.ui.config.UiProperties.DeckServerConfig;
import com.strgmai.dealer.ui.config.UiProperties.DealerEndpoint;
import com.strgmai.dealer.ui.model.ConfiguredClient;
import com.strgmai.dealer.ui.model.Eviction;
import com.strgmai.dealer.ui.model.LeaseRequestSnapshot;
import com.strgmai.dealer.ui.model.SessionSnapshot;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ClientName;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionId;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

/** The DEALER UI reads DEALER's state with the metrics key, and maps it to its own records. */
@Tag("concurrency")
class DealerClientTest {
    private static final String METRICS_KEY = "metrics-key-of-at-least-32-characters";
    /**
     * An address in a range that no network routes (RFC 5737's TEST-NET-1), so a connection to it is never accepted.
     */
    private static final String UNROUTABLE_URL = "http://192.0.2.1:80";
    /**
     * Generous, so that a test that isn't about timeouts doesn't reach this timeout on a slow machine, such as a cold,
     * instrumented JVM under PIT.
     */
    private static final int TIMEOUT_SECONDS = 10;
    /** The timeout tests' own timeout: short, against an answer that would come much later, or never. */
    private static final int SHORT_TIMEOUT_SECONDS = 1;
    private static final int SLOW_ANSWER_MILLIS = 8000;
    /** Two sessions, one with a lease and one without; a queued request; an eviction whose victim had no profile. */
    static final String STATE = """
            {"clients": [{"name": "agent-a", "priority": 50, "external_routing": true}],
             "servers": [{"name": "stub", "url": "http://localhost:8081", "server_type": "local", "reachable": true, "profiles": 3}],
             "queue": [{"client": "agent-b", "session_id": "s-2", "model": "large", "client_priority": 50, "request_priority": 70,
                        "waiting_ms": 1500, "reserved_profile": "stub/large"}],
             "sessions": [{"client": "agent-a", "session_id": "s-1", "model": "small-a", "deck_server": "stub", "server_type": "local",
                           "profile_id": "small-a", "lease_id": "lease-1", "lease_state": "ready", "lease_age_ms": 4200, "idle_ms": 300,
                           "in_flight": 1, "evict_pending": false, "requests": 3, "prompt_tokens": 120, "cached_tokens": 40,
                           "completion_tokens": 60, "cost_usd": 0.00042},
                          {"client": "agent-b", "session_id": "s-2", "model": null, "deck_server": null, "server_type": null,
                           "profile_id": null, "lease_id": null, "lease_state": "none", "lease_age_ms": null, "idle_ms": 1500,
                           "in_flight": 0, "evict_pending": false, "requests": 1, "prompt_tokens": 0, "cached_tokens": 0,
                           "completion_tokens": 0, "cost_usd": 0}],
             "evictions": [{"created_at": 1795545071, "victim_client": "agent-a", "victim_session": "s-0", "deck_server": "stub",
                            "profile_id": null, "by_client": "vip", "reason": "priority 80 > 50 needs large"}]}""";

    @RegisterExtension
    static final WireMockExtension DEALER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /**
     * A test turns this flag off when it stubs a response that the document doesn't allow. The test does so on purpose,
     * to see how the client copes.
     */
    private boolean responsesFollowTheContract = true;

    static UiProperties properties(final String dealerUrl, final List<DeckServerConfig> decks) {
        return properties(dealerUrl, decks, TIMEOUT_SECONDS);
    }

    private static UiProperties properties(
            final String dealerUrl,
            final List<DeckServerConfig> decks,
            final int timeoutSeconds
    ) {
        return new UiProperties(
                new DealerEndpoint(dealerUrl, new ApiKey(METRICS_KEY)),
                decks,
                1000,
                timeoutSeconds,
                timeoutSeconds
        );
    }

    /**
     * A first call loads the HTTP stack and warms up WireMock, so a timing check measures only the call that it's
     * about.
     */
    private static void warmUp() {
        DEALER.stubFor(get("/metrics/state").willReturn(okJson(STATE)));
        new DealerClient(properties(DEALER.baseUrl(), List.of())).state();
    }

    @AfterEach
    void everyRequestAndResponseFollowsTheContract() {
        DEALER.getAllServeEvents().forEach(served -> {
            final var request = served.getRequest();
            final var headers = new LinkedHashMap<String, String>();
            request.getHeaders()
                    .all()
                    .forEach(header -> headers.put(header.key(), header.firstValue()));
            ApiContract.DEALER.assertRequest(
                    request.getMethod().getName(),
                    request.getUrl(),
                    headers,
                    null
            );
            if (!responsesFollowTheContract) {
                return;
            }
            final var response = served.getResponse();
            final var contentType = response.getHeaders().getContentTypeHeader();
            final var responseBody = response.getBodyAsString();
            ApiContract.DEALER.assertResponse(
                    request.getMethod().getName(),
                    request.getUrl(),
                    response.getStatus(),
                    contentType.isPresent() ? contentType.mimeTypePart() : null,
                    responseBody.isEmpty() ? null : responseBody
            );
        });
    }

    @Test
    void dealersStateIsReadWithTheMetricsKeyIntoTheUisRecords() {
        DEALER.stubFor(get("/metrics/state").willReturn(okJson(STATE)));
        final var dealerSnapshot = new DealerClient(properties(DEALER.baseUrl(), List.of()))
                .state();
        assertThat(dealerSnapshot.sessions()).containsExactly(
                new SessionSnapshot(new ClientName("agent-a"), new SessionId("s-1"), new ModelName("small-a"), new ServerName("stub"), LOCAL,
                        new ModelProfileId("small-a"), READY, Duration.ofMillis(4200), Duration.ofMillis(300), 3, 120, 40, 60, 0.00042),
                new SessionSnapshot(new ClientName("agent-b"), new SessionId("s-2"), null, null, null, null, NONE, null,
                        Duration.ofMillis(1500), 1, 0, 0, 0, 0));
        assertThat(dealerSnapshot.queue())
                .containsExactly(
                        new LeaseRequestSnapshot(
                                new ClientName("agent-b"),
                                new SessionId("s-2"),
                                new ModelName("large"),
                                new Priority(50),
                                new Priority(70),
                                Duration.ofMillis(1500),
                                "stub/large"
                        )
                );
        assertThat(dealerSnapshot.evictions())
                .containsExactly(
                        new Eviction(
                                Instant.ofEpochSecond(1795545071),
                                new ClientName("agent-a"),
                                new SessionId("s-0"),
                                new ServerName("stub"),
                                null,
                                new ClientName("vip"),
                                "priority 80 > 50 needs large"
                        )
                );
        assertThat(dealerSnapshot.clients())
                .containsExactly(
                        new ConfiguredClient(new ClientName("agent-a"), new Priority(50), true)
                );
        DEALER.verify(
                getRequestedFor(urlEqualTo("/metrics/state"))
                        .withHeader("Authorization", equalTo("Bearer " + METRICS_KEY))
        );
    }

    @Test
    void aRefusalIsAnException() {
        DEALER.stubFor(
                get("/metrics/state")
                        .willReturn(
                                aResponse()
                                        .withStatus(401)
                                        .withHeader("Content-Type", "application/json")
                                        .withHeader("WWW-Authenticate", "Bearer")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Missing or invalid API key\", \"type\": \"authentication_error\", \"param\": null, \"code\": null}}"
                                        )
                        )
        );
        assertThatThrownBy(() -> new DealerClient(properties(DEALER.baseUrl(), List.of())).state())
                .isInstanceOf(HttpClientErrorException.Unauthorized.class);
    }

    /** The document requires a body; an empty one fails clearly rather than as a null somewhere later. */
    @Test
    void anAnswerWithoutAStateIsAnException() {
        responsesFollowTheContract = false;
        DEALER.stubFor(get("/metrics/state").willReturn(aResponse().withStatus(200)));
        assertThatThrownBy(() -> new DealerClient(properties(DEALER.baseUrl(), List.of())).state())
                .isInstanceOf(NullPointerException.class)
                .hasMessage("no state in the response");
    }

    /** The read timeout gives up long before the answer would come. */
    @Test
    void aSlowDealerTimesOut() {
        warmUp();
        DEALER.stubFor(
                get("/metrics/state").willReturn(okJson(STATE).withFixedDelay(SLOW_ANSWER_MILLIS))
        );
        final var impatient = new DealerClient(
                properties(DEALER.baseUrl(), List.of(), SHORT_TIMEOUT_SECONDS)
        );
        final var started = nanoTime();
        assertThatThrownBy(impatient::state).isInstanceOf(ResourceAccessException.class);
        assertThat(Duration.ofNanos(nanoTime() - started))
                .isLessThan(Duration.ofMillis(SLOW_ANSWER_MILLIS));
    }

    /** The connect timeout gives up long before the system's own, which takes a minute or more. */
    @Test
    void aDealerThatNeverAcceptsTheConnectionTimesOut() {
        warmUp();
        final var impatient = new DealerClient(
                properties(UNROUTABLE_URL, List.of(), SHORT_TIMEOUT_SECONDS)
        );
        final var started = nanoTime();
        assertThatThrownBy(impatient::state).isInstanceOf(ResourceAccessException.class);
        assertThat(Duration.ofNanos(nanoTime() - started))
                .isLessThan(Duration.ofSeconds(TIMEOUT_SECONDS));
    }
}
