package com.strgmai.deck.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.LeaseState.LOADING;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.WorkerState.LEASED;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.CHUNK;
import static com.strgmai.deck.client.model.DeckChatEvent.Kind.DONE;
import static java.lang.System.nanoTime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.client.config.DeckEndpoint;
import com.strgmai.deck.client.config.DeckTimeouts;
import com.strgmai.deck.client.exception.DeckConnectionException;
import com.strgmai.deck.client.exception.DeckContractException;
import com.strgmai.deck.client.exception.DeckLeaseConflictException;
import com.strgmai.deck.client.exception.DeckLeaseGoneException;
import com.strgmai.deck.client.exception.DeckResponseException;
import com.strgmai.deck.client.model.DeckLease;
import com.strgmai.deck.client.model.DeckProfile;
import com.strgmai.deck.client.model.DeckProfileState;
import com.strgmai.deck.client.model.DeckProfileState.Reduction;
import com.strgmai.deck.client.model.DeckWorker;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import com.strgmai.util.IdleTimeoutException;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

/**
 * DeckClient against a stand-in DECK server (WireMock): each call's request, how the client reads the responses, and
 * how failures become this client's exceptions. Each request that the client sends is checked against the DECK
 * document. So is each response that the stand-in gives. The document is the contract between DECK and its clients.
 */
@Tag("concurrency")
class DeckClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final DeckTimeouts TIMEOUTS = new DeckTimeouts(
            TIMEOUT,
            TIMEOUT,
            TIMEOUT,
            TIMEOUT,
            TIMEOUT
    );
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final ChatRequest SLOW_CHAT = ChatRequest.parse(
            "{\"stream\": true, \"messages\": []}",
            JSON
    );
    private static final int SLOW_ANSWER_MILLIS = 8000;
    /** An address in a range no network routes (RFC 5737's TEST-NET-1), so a connection to it is never accepted. */
    private static final String UNROUTABLE_URL = "http://192.0.2.1:80";
    private static final String DECK_KEY = "deck-key-of-at-least-32-characters";
    private static final String PROVIDER_CREDENTIAL = "provider-secret";
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final ModelName CHAT_MODEL = new ModelName("stub/small-a");
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse(
            "{\"stream\": true, \"messages\": []}",
            JSON
    );
    private static final String LEASE = """
            {"id": "lease-1", "profileId": "nebius/large", "sessionRef": "agent-a/s-1", "state": "ready", "createdAtMs": 1795545071000,
             "readyAtMs": 1795545074000, "usage": {"promptTokens": 0, "cachedTokens": 0, "completionTokens": 0, "estimated": false}}""";

    @RegisterExtension
    static final WireMockExtension DECK = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private final DeckClient deckClient = new DeckClient(
            new DeckEndpoint(DECK.baseUrl(), new ApiKey(DECK_KEY), PROVIDER_CREDENTIAL),
            TIMEOUTS,
            JSON
    );
    /**
     * Some tests stub a response that the document doesn't allow, on purpose, to see how the client copes. Such a test
     * turns the contract check off.
     */
    private boolean responsesFollowTheContract = true;

    @AfterEach
    void everyRequestAndResponseFollowsTheContract() {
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
            if (!responsesFollowTheContract) {
                return;
            }
            final var response = served.getResponse();
            final var contentType = response.getHeaders().getContentTypeHeader();
            final var responseBody = response.getBodyAsString();
            ApiContract.DECK.assertResponse(
                    request.getMethod().getName(),
                    request.getUrl(),
                    response.getStatus(),
                    contentType.isPresent() ? contentType.mimeTypePart() : null,
                    responseBody.isEmpty() ? null : responseBody
            );
        });
    }

    @Test
    void theModelProfilesAreReadWithTheirPricesAndWhatTheyReduce() {
        DECK.stubFor(get("/model-profiles").willReturn(okJson("""
                {"server": "nebius", "implementation": "external", "profiles": [
                  {"id": "nebius/large", "model": "Qwen3-235B", "contextWindow": 32768, "readiness": "loaded", "provider": null, "quantization": null, "loadingTimeMs": null, "maxLeases": null, "activeLeases": 0, "speeds": [],
                   "prices": {"inputPerMTok": 0.2, "cachedInputPerMTok": 0.05, "outputPerMTok": 0.6},
                   "limitations": {"leaseReductions": [{"profileId": "nebius/small", "leases": 1}]}},
                  {"id": "nebius/small", "model": "Qwen3-32B", "contextWindow": 8192, "readiness": "unloaded", "provider": null, "quantization": null, "loadingTimeMs": null, "maxLeases": null, "activeLeases": 0, "speeds": [],
                   "prices": {"inputPerMTok": 0, "cachedInputPerMTok": 0, "outputPerMTok": 0}, "limitations": {"leaseReductions": []}}]}""")));
        assertThat(deckClient.modelProfiles()).containsExactly(
                new DeckProfile(new ModelProfileId("nebius/large"), new ModelName("Qwen3-235B"), 32768, new TokenPrices(0.2, 0.05, 0.6),
                        List.of(new ModelProfileId("nebius/small"))),
                new DeckProfile(new ModelProfileId("nebius/small"), new ModelName("Qwen3-32B"), 8192, TokenPrices.NONE, List.of()));
        DECK.verify(1, getRequestedFor(urlEqualTo("/model-profiles"))
                .withHeader("Authorization", equalTo("Bearer " + DECK_KEY)));
    }

    @Test
    void aLeaseIsAcquiredForAProfileAndASession() {
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withHeader("Location", "/leases/lease-1")
                                        .withBody(LEASE)
                        )
        );
        assertThat(
                deckClient.acquireLease(
                        new ModelProfileId("nebius/large"),
                        new SessionRef("agent-a/s-1")
                )
        )
                .isEqualTo(new DeckLease(LEASE_ID, READY, Instant.ofEpochMilli(1795545074000L)));
        DECK.verify(postRequestedFor(urlEqualTo("/leases"))
                .withRequestBody(equalToJson("{\"profileId\": \"nebius/large\", \"sessionRef\": \"agent-a/s-1\"}")));
    }

    @Test
    void aLeaseThatActiveLeasesBlockNamesThem() {
        DECK.stubFor(post("/leases").willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody("""
                {"error": {"message": "Profile nebius/large is blocked by active leases", "type": "lease_conflict", "code": null, "param": null},
                 "blockers": ["lease-0"]}""")));
        assertThatThrownBy(() -> deckClient.acquireLease(new ModelProfileId("nebius/large"), new SessionRef("agent-a/s-1")))
                .isInstanceOfSatisfying(DeckLeaseConflictException.class, conflict -> {
                    assertThat(conflict.status()).isEqualTo(409);
                    assertThat(conflict.blockers()).containsExactly(new LeaseId("lease-0"));
                });
    }

    @Test
    void anErrorStatusBecomesADeckResponseExceptionWithDecksBody() {
        final var errorBody = "{\"error\": {\"message\": \"Unknown profile nebius/none\", \"type\": \"not_found\", \"code\": null, \"param\": null}}";
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(errorBody)
                        )
        );
        assertThatThrownBy(() -> deckClient.acquireLease(new ModelProfileId("nebius/none"), new SessionRef("agent-a/s-1")))
                .isInstanceOfSatisfying(DeckResponseException.class, error -> {
                    assertThat(error).isNotInstanceOf(DeckLeaseConflictException.class);
                    assertThat(error.status()).isEqualTo(404);
                    assertThat(error.body()).isEqualTo(errorBody);
                });
    }

    /**
     * DECK refuses a chat on a lease that it has ended ({@code 409 lease_inactive}) or doesn't know ({@code 404}): the
     * lease is gone (#118).
     */
    @Test
    void aChatOnALeaseDeckEndedOrDoesntKnowIsALeaseGone() {
        final var inactive = "{\"error\": {\"message\": \"Lease lease-1 is released\", \"type\": \"lease_inactive\", \"code\": null, \"param\": null}}";
        final var unknown = "{\"error\": {\"message\": \"Unknown lease: lease-2\", \"type\": \"not_found\", \"code\": null, \"param\": null}}";
        DECK.stubFor(post("/v1/chat/completions").withHeader("X-Lease-Id", equalTo("lease-1"))
                .willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody(inactive)));
        DECK.stubFor(post("/v1/chat/completions").withHeader("X-Lease-Id", equalTo("lease-2"))
                .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json").withBody(unknown)));
        assertThatThrownBy(() -> deckClient.openChatStream(LEASE_ID, CHAT_MODEL, CHAT_REQUEST)).isInstanceOfSatisfying(DeckLeaseGoneException.class, gone -> {
            assertThat(gone.status()).isEqualTo(409);
            assertThat(gone.body()).isEqualTo(inactive);
        });
        assertThatThrownBy(
                () -> deckClient.openChatStream(new LeaseId("lease-2"), CHAT_MODEL, CHAT_REQUEST)
        )
                .isInstanceOfSatisfying(
                        DeckLeaseGoneException.class,
                        gone -> assertThat(gone.status()).isEqualTo(404)
                );
    }

    /** A lease that DECK doesn't know is gone, for example after a restart (#118). */
    @Test
    void aLeaseDeckDoesntKnowIsGone() {
        final var unknown = "{\"error\": {\"message\": \"Unknown lease: lease-1\", \"type\": \"not_found\", \"code\": null, \"param\": null}}";
        DECK.stubFor(
                get("/leases/lease-1")
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(unknown)
                        )
        );
        assertThatThrownBy(() -> deckClient.lease(LEASE_ID))
                .isInstanceOfSatisfying(
                        DeckLeaseGoneException.class,
                        gone -> assertThat(gone.body()).isEqualTo(unknown)
                );
        // any other refusal stays an ordinary one
        DECK.stubFor(
                get("/leases/lease-2")
                        .willReturn(
                                aResponse()
                                        .withStatus(500)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Internal server error\", \"type\": \"server_error\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        assertThatThrownBy(() -> deckClient.lease(new LeaseId("lease-2")))
                .isInstanceOfSatisfying(DeckResponseException.class, refusal -> assertThat(refusal).isNotInstanceOf(DeckLeaseGoneException.class));
    }

    /**
     * Any other refusal of a chat stays an ordinary refusal: a 409 of another type, or one whose body isn't DECK's
     * error.
     */
    @Test
    void anotherRefusalOfAChatIsNoLeaseGone() {
        // the body that isn't JSON breaks the document, on purpose
        responsesFollowTheContract = false;
        final var conflict = "{\"error\": {\"message\": \"Busy\", \"type\": \"lease_conflict\", \"code\": null, \"param\": null}}";
        DECK.stubFor(post("/v1/chat/completions").withHeader("X-Lease-Id", equalTo("lease-1"))
                .willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json").withBody(conflict)));
        DECK.stubFor(post("/v1/chat/completions").withHeader("X-Lease-Id", equalTo("lease-2"))
                .willReturn(aResponse().withStatus(409).withHeader("Content-Type", "text/html").withBody("<html>Conflict</html>")));
        assertThatThrownBy(() -> deckClient.openChatStream(LEASE_ID, CHAT_MODEL, CHAT_REQUEST))
                .isInstanceOfSatisfying(DeckResponseException.class, refusal -> assertThat(refusal).isNotInstanceOf(DeckLeaseGoneException.class));
        assertThatThrownBy(() -> deckClient.openChatStream(new LeaseId("lease-2"), CHAT_MODEL, CHAT_REQUEST))
                .isInstanceOfSatisfying(DeckResponseException.class, refusal -> {
                    assertThat(refusal).isNotInstanceOf(DeckLeaseGoneException.class);
                    assertThat(refusal.body()).isEqualTo("<html>Conflict</html>");
                });
        DECK.stubFor(
                post("/v1/chat/completions")
                        .withHeader("X-Lease-Id", equalTo("lease-3"))
                        .willReturn(
                                aResponse()
                                        .withStatus(401)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Missing X-Provider-Authorization\", \"type\": \"authentication_error\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );
        assertThatThrownBy(
                () -> deckClient.openChatStream(new LeaseId("lease-3"), CHAT_MODEL, CHAT_REQUEST)
        )
                .isInstanceOfSatisfying(
                        DeckResponseException.class,
                        refusal -> assertThat(refusal).isNotInstanceOf(DeckLeaseGoneException.class)
                );
    }

    @Test
    void aServerThatCantBeReachedIsADeckConnectionException() {
        final var unreachable = new DeckClient(
                new DeckEndpoint("http://127.0.0.1:1", new ApiKey(DECK_KEY), null),
                TIMEOUTS,
                JSON
        );
        assertThatThrownBy(unreachable::modelProfiles)
                .isInstanceOf(DeckConnectionException.class)
                .hasMessage("DECK server at http://127.0.0.1:1 unreachable");
    }

    /** An answer without its body is outside deck.yaml (#211). */
    @Test
    void anAnswerWithoutItsBodyBreaksTheContract() {
        responsesFollowTheContract = false;
        DECK.stubFor(get("/model-profiles").willReturn(aResponse().withStatus(200)));
        DECK.stubFor(post("/leases").willReturn(aResponse().withStatus(201)));
        assertThatThrownBy(deckClient::modelProfiles)
                .isExactlyInstanceOf(DeckContractException.class)
                .hasMessage(
                        "DECK server at %s answered outside deck.yaml: no model profiles in the answer"
                                .formatted(DECK.baseUrl())
                );
        assertThatThrownBy(() -> acquireLease("agent-a/s-1"))
                .isExactlyInstanceOf(DeckContractException.class)
                .hasMessageEndingWith("answered outside deck.yaml: no lease in the answer");
    }

    /**
     * A body that doesn't parse is outside deck.yaml (#211). So is a value that the document doesn't allow, such as a
     * lease state that a newer DECK adds.
     */
    @Test
    void aBodyThatDoesntParseOrHoldsAnUnknownValueBreaksTheContract() {
        responsesFollowTheContract = false;
        DECK.stubFor(get("/leases/lease-1").willReturn(okJson("{\"id\": \"lease-1\", ")));
        DECK.stubFor(
                get("/leases/lease-2").willReturn(okJson(LEASE.replace("\"ready\"", "\"frozen\"")))
        );
        assertThatThrownBy(() -> deckClient.lease(LEASE_ID))
                .isExactlyInstanceOf(DeckContractException.class)
                .hasMessage("DECK server at " + DECK.baseUrl() + " answered outside deck.yaml")
                .hasCauseInstanceOf(RestClientException.class);
        assertThatThrownBy(() -> deckClient.lease(new LeaseId("lease-2")))
                .isExactlyInstanceOf(DeckContractException.class)
                .hasCauseInstanceOf(RestClientException.class);
    }

    /**
     * A lease call whose connection DECK drops before it answers fails as a connection does (#211). Spring reads a
     * POST's status only while it reads the answer. So this failure comes as Spring's RestClientException, caused by an
     * IOException.
     */
    @Test
    void aLeaseCallWhoseConnectionDeckDropsIsADeckConnectionException() {
        responsesFollowTheContract = false;
        DECK.stubFor(
                post("/leases")
                        .withRequestBody(matchingJsonPath("$.sessionRef", equalTo("agent-a/s-1")))
                        .willReturn(aResponse().withFault(Fault.EMPTY_RESPONSE))
        );
        DECK.stubFor(
                post("/leases")
                        .withRequestBody(matchingJsonPath("$.sessionRef", equalTo("agent-a/s-2")))
                        .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER))
        );
        assertThatThrownBy(() -> acquireLease("agent-a/s-1"))
                .isExactlyInstanceOf(DeckConnectionException.class)
                .hasMessage("DECK server at " + DECK.baseUrl() + " unreachable");
        assertThatThrownBy(() -> acquireLease("agent-a/s-2"))
                .isExactlyInstanceOf(DeckConnectionException.class);
    }

    /**
     * An answer that isn't HTTP is outside deck.yaml, and so is a 409 whose body isn't DECK's conflict (#211). Spring
     * can't read a status code from the first, and throws IllegalArgumentException.
     */
    @Test
    void anAnswerThatIsntHttpOrAConflictThatIsntDecksBreaksTheContract() {
        responsesFollowTheContract = false;
        DECK.stubFor(
                get("/leases/lease-1")
                        .willReturn(aResponse().withFault(Fault.RANDOM_DATA_THEN_CLOSE))
        );
        DECK.stubFor(
                post("/leases")
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "text/html")
                                        .withBody("<html>Conflict</html>")
                        )
        );
        assertThatThrownBy(() -> deckClient.lease(LEASE_ID))
                .isExactlyInstanceOf(DeckContractException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> acquireLease("agent-a/s-1"))
                .isExactlyInstanceOf(DeckContractException.class)
                .hasMessage("DECK server at " + DECK.baseUrl() + " answered outside deck.yaml");
    }

    /**
     * A chunk that breaks off before the answer ends is a connection that fails, on a read and on a lease call alike
     * (#211).
     */
    @Test
    void anAnswerThatBreaksOffIsADeckConnectionException() {
        responsesFollowTheContract = false;
        DECK.stubFor(
                get("/leases/lease-1")
                        .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
        );
        DECK.stubFor(
                post("/leases").willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
        );
        assertThatThrownBy(() -> deckClient.lease(LEASE_ID))
                .isExactlyInstanceOf(DeckConnectionException.class);
        assertThatThrownBy(() -> acquireLease("agent-a/s-1"))
                .isExactlyInstanceOf(DeckConnectionException.class);
    }

    /** Acquires a lease on profile {@code nebius/large} for the session {@code sessionRef} names. */
    private DeckLease acquireLease(final String sessionRef) {
        return deckClient.acquireLease(
                new ModelProfileId("nebius/large"),
                new SessionRef(sessionRef)
        );
    }

    /**
     * A DECK server that doesn't answer in time counts as unreachable. The caller waits no longer than the read
     * timeout.
     */
    @Test
    void aLeaseCallThatDoesntAnswerInTimeFails() {
        DECK.stubFor(
                get("/leases/lease-1").willReturn(okJson(LEASE).withFixedDelay(SLOW_ANSWER_MILLIS))
        );
        final var impatient = new DeckClient(
                new DeckEndpoint(DECK.baseUrl(), new ApiKey(DECK_KEY), null),
                new DeckTimeouts(TIMEOUT, SHORT, TIMEOUT, TIMEOUT, TIMEOUT),
                JSON
        );
        assertThatThrownBy(() -> impatient.lease(LEASE_ID))
                .isInstanceOf(DeckConnectionException.class);
    }

    @Test
    void aChatCompletionThatDoesntStartInTimeFails() {
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody("data: [DONE]\n\n")
                                        .withFixedDelay(SLOW_ANSWER_MILLIS)
                        )
        );
        final var impatient = new DeckClient(
                new DeckEndpoint(DECK.baseUrl(), new ApiKey(DECK_KEY), null),
                new DeckTimeouts(TIMEOUT, TIMEOUT, TIMEOUT, TIMEOUT, SHORT),
                JSON
        );
        assertThatThrownBy(
                () -> impatient.openChatStream(LEASE_ID, new ModelName("stub/small-a"), ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON))
        )
                .isInstanceOf(DeckConnectionException.class);
    }

    /** For both kinds of call, connecting to an address that nothing answers on gives up after the connect timeout. */
    @Test
    void aServerThatDoesntAcceptTheConnectionInTimeFails() {
        // a first call loads the HTTP stack and warms up WireMock,
        // so the time measured is only the connection attempts' time
        DECK.stubFor(get("/leases/lease-1").willReturn(okJson(LEASE)));
        deckClient.lease(LEASE_ID);
        final var nowhere = new DeckClient(
                new DeckEndpoint(UNROUTABLE_URL, new ApiKey(DECK_KEY), null),
                new DeckTimeouts(SHORT, TIMEOUT, SHORT, TIMEOUT, TIMEOUT),
                JSON
        );
        final var started = nanoTime();
        assertThatThrownBy(nowhere::modelProfiles).isInstanceOf(DeckConnectionException.class);
        assertThatThrownBy(
                () -> nowhere.openChatStream(LEASE_ID, new ModelName("stub/small-a"), ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON))
        )
                .isInstanceOf(DeckConnectionException.class);
        assertThat(Duration.ofNanos(nanoTime() - started)).isLessThan(TIMEOUT);
    }

    @Test
    void aLeaseIsReadReleasedAndEvictedByItsId() {
        DECK.stubFor(
                get("/leases/lease-1")
                        .willReturn(
                                okJson(
                                        LEASE.replace("\"ready\"", "\"loading\"")
                                                .replace(
                                                        "\"readyAtMs\": 1795545074000",
                                                        "\"readyAtMs\": null"
                                                )
                                )
                        )
        );
        DECK.stubFor(delete("/leases/lease-1").willReturn(aResponse().withStatus(204)));
        DECK.stubFor(
                post("/leases/lease-1/evict")
                        .willReturn(okJson(LEASE.replace("\"ready\"", "\"evicted\"")))
        );
        assertThat(deckClient.lease(LEASE_ID)).isEqualTo(new DeckLease(LEASE_ID, LOADING, null));
        deckClient.releaseLease(LEASE_ID);
        deckClient.evictLease(LEASE_ID);
        DECK.verify(deleteRequestedFor(urlEqualTo("/leases/lease-1")));
        DECK.verify(postRequestedFor(urlEqualTo("/leases/lease-1/evict")));
    }

    @Test
    void theStateIsReadWithItsProfilesAndWorkers() {
        DECK.stubFor(get("/metrics/state").willReturn(okJson("""
                {"server": "stub", "implementation": "stub", "provider": null, "spendUsd": 0.25, "leases": [],
                 "workers": [{"id": "w1", "loadedProfile": "small-a", "state": "leased"}],
                 "profiles": [{"id": "small-a", "model": "stub/small-a", "provider": null, "contextWindow": 32768, "readiness": "loaded",
                               "quantization": {"format": "q4_k_m", "bitsPerWeight": 4.0}, "loadingTimeMs": 3000, "activeLeases": 1, "maxLeases": 2,
                               "speeds": [{"contextTokens": 4096, "prefillTokensPerSecond": 800, "decodeTokensPerSecond": 40}],
                               "prices": {"inputPerMTok": 0, "cachedInputPerMTok": 0, "outputPerMTok": 0},
                               "limitations": {"leaseReductions": [{"profileId": "large", "leases": 1}]}}]}""")));
        final var state = deckClient.state();
        assertThat(state.implementation()).isEqualTo(STUB);
        assertThat(state.spendUsd()).isEqualTo(0.25);
        assertThat(state.workers()).containsExactly(new DeckWorker("w1", "small-a", LEASED));
        assertThat(state.profiles())
                .containsExactly(
                        new DeckProfileState(
                                new ModelProfileId("small-a"),
                                32768,
                                LOADED,
                                Duration.ofSeconds(3),
                                1,
                                2,
                                List.of(new Reduction(new ModelProfileId("large"), 1))
                        )
                );
    }

    /**
     * The client reads a server without workers or spend as having none of either. It does the same for a profile
     * without a budget or a loading time.
     */
    @Test
    void aStateWithoutWorkersOrSpendReadsAsNone() {
        DECK.stubFor(get("/metrics/state").willReturn(okJson("""
                {"server": "nebius", "implementation": "external", "provider": "nebius", "workers": [], "spendUsd": 0, "leases": [],
                 "profiles": [{"id": "nebius/large", "model": "Qwen3-235B", "contextWindow": 32768, "readiness": "loaded", "provider": null, "quantization": null, "loadingTimeMs": null, "maxLeases": null, "activeLeases": 0, "speeds": [],
                               "prices": {"inputPerMTok": 0.2, "cachedInputPerMTok": 0.05, "outputPerMTok": 0.6}, "limitations": {"leaseReductions": []}}]}""")));
        final var state = deckClient.state();
        assertThat(state.provider()).isEqualTo("nebius");
        assertThat(state.spendUsd()).isZero();
        assertThat(state.workers()).isEmpty();
        assertThat(state.profiles())
                .containsExactly(
                        new DeckProfileState(
                                new ModelProfileId("nebius/large"),
                                32768,
                                LOADED,
                                null,
                                0,
                                null,
                                List.of()
                        )
                );
    }

    @Test
    void aChatCompletionIsSentOnTheLeaseForTheProfilesModelAskingForUsage() throws IOException {
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(
                                                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"}}]}\n\ndata: [DONE]\n\n"
                                        )
                        )
        );
        final var chatRequest = ChatRequest.parse(
                "{\"model\": \"auto-32k\", \"stream\": true, \"temperature\": 0.2, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                JSON
        );
        try (var events = deckClient.openChatStream(LEASE_ID, new ModelName("Qwen3-235B"), chatRequest)) {
            final var first = events.nextEvent();
            assertThat(first).isNotNull();
            assertThat(first.kind()).isEqualTo(CHUNK);
            final var done = events.nextEvent();
            assertThat(done).isNotNull();
            assertThat(done.kind()).isEqualTo(DONE);
            assertThat(events.nextEvent()).isNull();
        }
        DECK.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("X-Lease-Id", equalTo("lease-1"))
                .withHeader("X-Provider-Authorization", equalTo("Bearer " + PROVIDER_CREDENTIAL))
                .withRequestBody(matchingJsonPath("$.model", equalTo("Qwen3-235B")))
                .withRequestBody(matchingJsonPath("$.stream_options.include_usage", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.temperature", equalTo("0.2"))));
    }

    /**
     * #426: DECK's answer that keeps sending a piece every 500 ms outlasts the idle timeout, although the whole answer
     * takes 2 seconds longer than the timeout. A piece that comes up to 5 seconds late still comes in time (#539).
     */
    @Test
    void aChatAnswerThatKeepsSendingOutlastsTheIdleTimeout() throws IOException {
        final var pieceGap = Duration.ofMillis(500);
        // room for a late piece; working code fails only if a piece is later than this
        final var idleTimeout = pieceGap.plusSeconds(5);
        // longer than the idle timeout, so a timeout that never restarts fails the test
        final var answerDuration = idleTimeout.plusSeconds(2);
        final var pieces = (int) answerDuration.dividedBy(pieceGap);
        deckAnswersSlowly(pieces, (int) answerDuration.toMillis());

        try (var events = openSlowChat(idleTimeout, answerDuration.plusSeconds(20))) {
            assertThat(eventsReadToTheEnd(events)).isEqualTo(4);
        }
    }

    /**
     * #426: DECK's answer that sends nothing for longer than the idle timeout is cut off. Its pieces come 6 seconds
     * apart, the first one 6 seconds after the request. So an idle timeout of 1 second that a busy machine runs late
     * still comes first. The cap is longer than the whole answer, so it can't end the answer first (#539).
     */
    @Test
    void aChatAnswerThatGoesSilentIsCutOff() throws IOException {
        final var idleTimeout = Duration.ofSeconds(1);
        final var answerDuration = Duration.ofSeconds(12);
        deckAnswersSlowly(2, (int) answerDuration.toMillis());

        try (var events = openSlowChat(idleTimeout, answerDuration.plusSeconds(20))) {
            assertThatThrownBy(() -> eventsReadToTheEnd(events))
                    .isInstanceOf(IdleTimeoutException.class)
                    .hasMessage("No data for 1 s");
        }
    }

    /** A chat with a client whose chats may send nothing for {@code idleTimeout}, and may take {@code chatCap}. */
    private static DeckChatStream openSlowChat(final Duration idleTimeout, final Duration chatCap) {
        final var deckClient = new DeckClient(
                new DeckEndpoint(DECK.baseUrl(), new ApiKey(DECK_KEY), null),
                new DeckTimeouts(
                        TIMEOUT,
                        TIMEOUT,
                        TIMEOUT,
                        idleTimeout,
                        chatCap
                ),
                JSON
        );
        return deckClient.openChatStream(LEASE_ID, new ModelName("stub/small-a"), SLOW_CHAT);
    }

    /** DECK answers a chat with four events, in {@code chunks} pieces spread over {@code totalMillis}. */
    private static void deckAnswersSlowly(
            final int chunks,
            final int totalMillis
    ) {
        DECK.stubFor(post("/v1/chat/completions").willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(
                        "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"a\"}}]}\n\n".repeat(3)
                                + "data: [DONE]\n\n"
                )
                .withChunkedDribbleDelay(chunks, totalMillis)));
    }

    /** Reads the stream to its end, and says how many events it had. */
    private static int eventsReadToTheEnd(final DeckChatStream events) throws IOException {
        int count = 0;
        while (events.nextEvent() != null) {
            count++;
        }
        return count;
    }

    /** An empty body is a stream that ended at once: the caller sees no events, and so no completion. */
    @Test
    void anEmptyChatResponseIsAStreamWithoutEvents() throws IOException {
        // a broken DECK server: a stream must carry events
        responsesFollowTheContract = false;
        DECK.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "text/event-stream")
                        )
        );
        final var withoutCredential = new DeckClient(
                new DeckEndpoint(DECK.baseUrl(), new ApiKey(DECK_KEY), null),
                TIMEOUTS,
                JSON
        );
        try (var events = withoutCredential.openChatStream(LEASE_ID, new ModelName("stub/small-a"), ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON))) {
            assertThat(events.nextEvent()).isNull();
        }
        DECK.verify(
                postRequestedFor(urlEqualTo("/v1/chat/completions"))
                        .withoutHeader("X-Provider-Authorization")
        );
    }
}
