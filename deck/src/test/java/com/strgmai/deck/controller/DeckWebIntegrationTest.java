package com.strgmai.deck.controller;

import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.LeaseState.EVICTED;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.RATE_LIMITED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.REQUEST_REJECTED;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.UNAVAILABLE;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.UNREADABLE;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.DeckWebTestApplication;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.exception.LeaseInactiveException;
import com.strgmai.deck.exception.LeaseNotReadyException;
import com.strgmai.deck.exception.ProviderCredentialMissingException;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.exception.UnknownLeaseException;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.model.LeaseAcquisition;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.repository.TestDatabaseConfiguration;
import com.strgmai.deck.service.DeckServer;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.ServerName;
import com.strgmai.types.SessionRef;
import com.strgmai.types.TokenPrices;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * DECK's web layer over HTTP, on a real server. The test covers:
 * <ul>
 * <li>every endpoint;</li>
 * <li>the errors that each documented status stands for;</li>
 * <li>the key that every endpoint requires, except the documents and health;</li>
 * <li>how a stream ends.</li>
 * </ul>
 * Every response that DECK gives is checked against the DECK document. The document is the contract between DECK and
 * its clients.
 */
@SpringBootTest(classes = DeckWebTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.import=classpath:deck-defaults.yml", "deck.server-name=test", "deck.api-key=" + DeckWebIntegrationTest.DECK_KEY,
        "deck.deployment-migrations.locations=classpath:db/test-deployment"})
@Import(TestDatabaseConfiguration.class)
class DeckWebIntegrationTest {
    static final String DECK_KEY = "deck-key-of-at-least-32-characters";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    private static final LeaseId LEASE_ID = new LeaseId("lease-1");
    private static final ModelProfileId PROFILE_ID = new ModelProfileId("small-a");
    private static final SessionRef SESSION_REF = new SessionRef("agent-a/s-1");
    private static final LeaseSnapshot LEASE = new LeaseSnapshot(
            LEASE_ID,
            PROFILE_ID,
            READY,
            SESSION_REF,
            Instant.ofEpochMilli(1000),
            Instant.ofEpochMilli(2000),
            new TokenUsage(10, 0, 5, false),
            TokenPrices.NONE
    );
    private static final OfferedProfile PROFILE = new OfferedProfile(
            PROFILE_ID,
            new ModelName("stub/small-a"),
            null,
            32768,
            null,
            LOADED,
            3000,
            List.of(),
            new Prices(0.1, 0.05, 0.3),
            null,
            1,
            List.of()
    );
    private static final String CHAT_REQUEST = "{\"model\": \"small-a\", \"stream\": true, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}";
    private static final String CHUNK = "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub/small-a\"," + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n";

    @LocalServerPort
    private int port;

    @MockitoBean
    private DeckServer server;

    private record Response(
            int status,
            @Nullable String contentType,
            String body,
            HttpHeaders headers
    ) {
        JsonNode json() {
            return JSON.readTree(body);
        }

        String errorType() {
            return json().path("error").path("type").asString();
        }
    }

    /** Sends a request, and checks DECK's response against the document. */
    private Response send(
            final String method,
            final String path,
            final @Nullable String key,
            final @Nullable String body,
            final String... headers
    ) throws IOException, InterruptedException {
        final var response = sendOutsideTheApi(method, path, key, body, headers);
        ApiContract.DECK.assertResponse(
                method,
                path,
                response.status(),
                response.contentType(),
                response.body().isEmpty() ? null : response.body()
        );
        return response;
    }

    private Response sendOutsideTheApi(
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
        final var response = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString(UTF_8));
        return new Response(
                response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(null),
                response.body(),
                response.headers()
        );
    }

    private Response chat(final String... headers) throws IOException, InterruptedException {
        return send("POST", "/v1/chat/completions", DECK_KEY, CHAT_REQUEST, headers);
    }

    @Test
    void everyEndpointNeedsTheDeckKey() throws Exception {
        final var withoutKey = send("GET", "/model-profiles", null, null);
        assertThat(withoutKey.status()).isEqualTo(401);
        assertThat(withoutKey.errorType()).isEqualTo("authentication_error");
        assertThat(withoutKey.contentType()).startsWith("application/json");
        assertThat(send("GET", "/leases", "wrong-key", null).status()).isEqualTo(401);
    }

    @Test
    void theDocumentsAndHealthNeedNoKey() throws Exception {
        assertThat(sendOutsideTheApi("GET", "/openapi/deck.yaml", null, null).status())
                .isEqualTo(200);
        assertThat(sendOutsideTheApi("GET", "/actuator/health", null, null).status())
                .isEqualTo(200);
    }

    /** The documents and Swagger UI need no key. Their answer is never a 401. */
    @Test
    void thePathsOutsideTheApiAreNotFiltered() {
        final var openPaths = List.of(
                "/swagger-ui.html",
                "/swagger-ui/index.html",
                "/v3/api-docs",
                "/v3/api-docs.yaml"
        );
        assertThat(openPaths).allSatisfy(path -> {
            final var status = sendOutsideTheApi("GET", path, null, null).status();
            assertThat(status).as(path).isNotEqualTo(401);
        });
    }

    /** A path that isn't plain, or only starts with an open path's text, still needs DEALER's key (#530). */
    @Test
    void aPathThatIsntPlainNeedsTheKey() {
        final var notPlainPaths = List.of(
                "/actuator/health/../../model-profiles",
                "/openapi/../leases",
                "/actuatorx",
                "/error"
        );
        assertThat(notPlainPaths).allSatisfy(path -> {
            final var status = sendOutsideTheApi("GET", path, null, null).status();
            assertThat(status).as(path).isEqualTo(401);
        });
    }

    @Test
    void theModelProfilesAreTheServersProfiles() throws Exception {
        when(server.modelProfiles())
                .thenReturn(new OfferedProfiles(new ServerName("test"), STUB, List.of(PROFILE)));
        final var response = send("GET", "/model-profiles", DECK_KEY, null);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.json().path("profiles").get(0).path("id").asString())
                .isEqualTo("small-a");
    }

    @Test
    void aNewLeaseIsCreatedAndAHeldOneReturned() throws Exception {
        final var leaseRequest = "{\"profileId\": \"small-a\", \"sessionRef\": \"agent-a/s-1\"}";
        when(server.acquireLease(PROFILE_ID, SESSION_REF))
                .thenReturn(new LeaseAcquisition(LEASE, true), new LeaseAcquisition(LEASE, false));
        final var created = send("POST", "/leases", DECK_KEY, leaseRequest);
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.headers().firstValue("Location")).hasValue("/leases/lease-1");
        assertThat(created.json().path("readyAtMs").asLong()).isEqualTo(2000);
        assertThat(send("POST", "/leases", DECK_KEY, leaseRequest).status()).isEqualTo(200);
    }

    @Test
    void aLeaseRequestThatIsntValidIsRejected() throws Exception {
        final var notJson = send("POST", "/leases", DECK_KEY, "{");
        assertThat(notJson.status()).isEqualTo(400);
        assertThat(notJson.json().path("error").path("message").asString())
                .isEqualTo("The request body isn't valid JSON");
        final var badProfileId = send(
                "POST",
                "/leases",
                DECK_KEY,
                "{\"profileId\": \"small a\", \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(badProfileId.status()).isEqualTo(400);
        assertThat(badProfileId.json().path("error").path("param").asString())
                .isEqualTo("profileId");
        assertThat(badProfileId.json().path("error").path("message").asString())
                .isEqualTo("The request body doesn't match the expected schema at profileId");
        final var incomplete = send("POST", "/leases", DECK_KEY, "{\"profileId\": \"small-a\"}");
        assertThat(incomplete.status()).isEqualTo(400);
        assertThat(incomplete.json().path("error").path("param").asString())
                .isEqualTo("sessionRef");
        assertThat(incomplete.json().path("error").path("message").asString())
                .isEqualTo("Invalid request body: sessionRef must not be null");
        final var withoutBody = send(
                "POST",
                "/leases",
                DECK_KEY,
                null,
                "Content-Type",
                "application/json"
        );
        assertThat(withoutBody.status()).isEqualTo(400);
        assertThat(withoutBody.json().path("error").path("message").asString())
                .isEqualTo("The request body is missing or unreadable");
        final var objectForAString = send(
                "POST",
                "/leases",
                DECK_KEY,
                "{\"profileId\": {\"id\": \"small-a\"}, \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(objectForAString.status()).isEqualTo(400);
        assertThat(objectForAString.json().path("error").path("message").asString())
                .isEqualTo("The request body doesn't match the expected schema at profileId");
        assertThat(objectForAString.json().path("error").path("param").asString())
                .isEqualTo("profileId");
        final var mistyped = send(
                "POST",
                "/leases",
                DECK_KEY,
                "{\"profileId\": [\"small-a\"], \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(mistyped.status()).isEqualTo(400);
        assertThat(mistyped.json().path("error").path("param").asString()).isEqualTo("profileId");
    }

    @Test
    void aLeaseOnAnUnknownOrFullProfileIsRefused() throws Exception {
        when(server.acquireLease(new ModelProfileId("none"), SESSION_REF))
                .thenThrow(new UnknownProfileException(new ModelProfileId("none")));
        when(server.acquireLease(PROFILE_ID, SESSION_REF))
                .thenThrow(
                        new LeaseConflictException(
                                "Profile small-a is blocked by active leases",
                                List.of(new LeaseId("lease-0"))
                        )
                );
        final var unknown = send(
                "POST",
                "/leases",
                DECK_KEY,
                "{\"profileId\": \"none\", \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.errorType()).isEqualTo("not_found");
        final var conflict = send(
                "POST",
                "/leases",
                DECK_KEY,
                "{\"profileId\": \"small-a\", \"sessionRef\": \"agent-a/s-1\"}"
        );
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorType()).isEqualTo("lease_conflict");
        assertThat(conflict.json().path("blockers").get(0).asString()).isEqualTo("lease-0");
    }

    /**
     * A filter's profile name in another form can't name any profile. So DECK refuses it, as it refuses the same name
     * in a lease body (D432).
     */
    @Test
    void aLeaseFilterWithAProfileNameInAnotherFormIsRejected() throws Exception {
        final var withASpace = send("GET", "/leases?profileId=small%20a", DECK_KEY, null);
        assertThat(withASpace.status()).isEqualTo(400);
        assertThat(withASpace.json().path("error").path("param").asString())
                .isEqualTo("profileId");
        assertThat(send("GET", "/leases?profileId=", DECK_KEY, null).status()).isEqualTo(400);
    }

    /**
     * A reference whose client's name DEALER escaped, percent-encoded once more in the query, reaches DECK as DEALER
     * wrote it (#566).
     */
    @Test
    void aSessionReferenceWithAnEscapedNameFiltersTheLeases() throws Exception {
        when(server.leases(null, new SessionRef("team%2Fa/1"))).thenReturn(List.of(LEASE));
        final var filtered = send("GET", "/leases?sessionRef=team%252Fa/1", DECK_KEY, null);
        assertThat(filtered.json().path("leases")).hasSize(1);
    }

    @Test
    void theLeasesAreListedReadReleasedAndEvicted() throws Exception {
        when(server.leases(PROFILE_ID, SESSION_REF)).thenReturn(List.of(LEASE));
        when(server.leases(null, null)).thenReturn(List.of());
        when(server.lease(LEASE_ID)).thenReturn(LEASE);
        when(server.evictLease(LEASE_ID)).thenReturn(LEASE);
        doThrow(new UnknownLeaseException(new LeaseId("lease-none")))
                .when(server)
                .releaseLease(new LeaseId("lease-none"));
        assertThat(
                send("GET", "/leases?profileId=small-a&sessionRef=agent-a/s-1", DECK_KEY, null)
                        .json()
                        .path("leases")
        )
                .hasSize(1);
        assertThat(send("GET", "/leases", DECK_KEY, null).json().path("leases")).isEmpty();
        assertThat(send("GET", "/leases/lease-1", DECK_KEY, null).json().path("id").asString())
                .isEqualTo("lease-1");
        assertThat(send("DELETE", "/leases/lease-1", DECK_KEY, null).status()).isEqualTo(204);
        verify(server).releaseLease(LEASE_ID);
        assertThat(send("POST", "/leases/lease-1/evict", DECK_KEY, null).status()).isEqualTo(200);
        final var unknown = send("DELETE", "/leases/lease-none", DECK_KEY, null);
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(unknown.errorType()).isEqualTo("not_found");
    }

    @Test
    void theStateIsTheServersState() throws Exception {
        when(server.state())
                .thenReturn(
                        new ServerState(
                                new ServerName("test"),
                                STUB,
                                null,
                                List.of(PROFILE),
                                List.of(LEASE),
                                List.of(),
                                0.5
                        )
                );
        final var response = send("GET", "/metrics/state", DECK_KEY, null);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.json().path("spendUsd").asDouble()).isEqualTo(0.5);
    }

    @Test
    void anUnexpectedFailureIsA500WithoutItsDetails() throws Exception {
        when(server.state()).thenThrow(new IllegalStateException("secret details"));
        final var response = send("GET", "/metrics/state", DECK_KEY, null);
        assertThat(response.status()).isEqualTo(500);
        assertThat(response.json().path("error").path("message").asString())
                .isEqualTo("Internal server error");
    }

    @Test
    void springMvcsOwnErrorsHaveTheDocumentedBody() throws Exception {
        final var unknownPath = sendOutsideTheApi("GET", "/no-such-path", DECK_KEY, null);
        assertThat(unknownPath.status()).isEqualTo(404);
        assertThat(unknownPath.errorType()).isEqualTo("not_found");
        assertThat(unknownPath.json().path("error").path("message").asString())
                .isEqualTo("Unknown path: /no-such-path");
        final var wrongMethod = sendOutsideTheApi("PUT", "/model-profiles", DECK_KEY, null);
        assertThat(wrongMethod.status()).isEqualTo(405);
        assertThat(wrongMethod.errorType()).isEqualTo("invalid_request_error");
    }

    @Test
    void aStreamedCompletionIsTheServersEvents() throws Exception {
        when(server.openChatStream(eq(LEASE_ID), eq("Bearer provider-key"), any())).thenReturn(out -> {
            out.write(CHUNK.getBytes(UTF_8));
            out.write("data: [DONE]\n\n".getBytes(UTF_8));
        });
        final var response = chat(
                "X-Lease-Id",
                "lease-1",
                "X-Provider-Authorization",
                "Bearer provider-key"
        );
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.contentType()).startsWith("text/event-stream");
        assertThat(response.body()).isEqualTo(CHUNK + "data: [DONE]\n\n");
    }

    @Test
    void aChatRequestThatIsntValidIsRejected() throws Exception {
        assertThat(chat().errorType()).isEqualTo("invalid_request_error");
        assertThat(chat("X-Lease-Id", " ").json().path("error").path("message").asString())
                .isEqualTo("Missing required header X-Lease-Id");
        final var notJson = send(
                "POST",
                "/v1/chat/completions",
                DECK_KEY,
                "{",
                "X-Lease-Id",
                "lease-1"
        );
        assertThat(notJson.status()).isEqualTo(400);
        final var notStreamed = send(
                "POST",
                "/v1/chat/completions",
                DECK_KEY,
                "{\"stream\": false, \"messages\": []}",
                "X-Lease-Id",
                "lease-1"
        );
        assertThat(notStreamed.status()).isEqualTo(400);
        assertThat(notStreamed.json().path("error").path("message").asString())
                .isEqualTo("Streaming only: set \"stream\": true");
    }

    @Test
    void aChatOnAnEndedLeaseOrWithoutACredentialIsRefused() throws Exception {
        when(server.openChatStream(eq(LEASE_ID), isNull(), any()))
                .thenThrow(new ProviderCredentialMissingException());
        when(server.openChatStream(eq(new LeaseId("lease-ended")), any(), any()))
                .thenThrow(new LeaseInactiveException(new LeaseId("lease-ended"), EVICTED));
        final var withoutCredential = chat("X-Lease-Id", "lease-1");
        assertThat(withoutCredential.status()).isEqualTo(401);
        assertThat(withoutCredential.errorType()).isEqualTo("authentication_error");
        final var ended = chat("X-Lease-Id", "lease-ended");
        assertThat(ended.status()).isEqualTo(409);
        assertThat(ended.errorType()).isEqualTo("lease_inactive");
    }

    @Test
    void anUpstreamServerThatTimesOutIsA504AndOneThatRefusesTheConnectionA502() throws Exception {
        when(server.openChatStream(any(), any(), any()))
                .thenThrow(new UpstreamUnreachableException("Provider nebius unreachable: timed out", true))
                .thenThrow(new UpstreamUnreachableException("Provider nebius unreachable: refused", false));
        final var timedOut = chat("X-Lease-Id", "lease-1");
        assertThat(timedOut.status()).isEqualTo(504);
        assertThat(timedOut.errorType()).isEqualTo("upstream_error");
        final var refused = chat("X-Lease-Id", "lease-1");
        assertThat(refused.status()).isEqualTo(502);
        assertThat(refused.errorType()).isEqualTo("upstream_error");
    }

    /** DECK's own wait for a lease's instance timed out: a 503, with the time to ask again. */
    @Test
    void aLeaseWhoseInstanceDidntRunInTimeIsA503WithRetryAfter() throws Exception {
        when(server.openChatStream(any(), any(), any()))
                .thenThrow(new LeaseNotReadyException(
                        LEASE_ID,
                        Duration.ofMinutes(10),
                        Duration.ofSeconds(2)
                ));
        final var response = chat("X-Lease-Id", "lease-1");
        assertThat(response.status()).isEqualTo(503);
        assertThat(response.errorType()).isEqualTo("lease_not_ready");
        assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
        assertThat(response.json().path("error").path("message").asString())
                .isEqualTo("Lease " + LEASE_ID + "'s instance didn't run within 600 s");
    }

    /** The provider's refusal keeps its own body and Retry-After, under the status that its reason maps to. */
    @Test
    void aProvidersRefusalIsPassedOnUnderTheStatusItsReasonMapsTo() throws Exception {
        final var providerBody = "{\"error\": {\"message\": \"Rate limit reached\", \"type\": \"rate_limit\"}}";
        when(server.openChatStream(eq(new LeaseId("limited")), any(), any()))
                .thenThrow(
                        new UpstreamRefusedException(
                                RATE_LIMITED,
                                "Provider nebius error 429",
                                providerBody,
                                "7"
                        )
                );
        when(server.openChatStream(eq(new LeaseId("denied")), any(), any()))
                .thenThrow(
                        new UpstreamRefusedException(
                                CREDENTIAL_REJECTED,
                                "Provider nebius error 403",
                                "",
                                null
                        )
                );
        when(server.openChatStream(eq(new LeaseId("rejected")), any(), any()))
                .thenThrow(
                        new UpstreamRefusedException(
                                REQUEST_REJECTED,
                                "Provider nebius error 422",
                                "",
                                null
                        )
                );
        when(server.openChatStream(eq(new LeaseId("unavailable")), any(), any()))
                .thenThrow(
                        new UpstreamRefusedException(
                                UNAVAILABLE,
                                "Provider nebius error 500",
                                "",
                                null
                        )
                );
        when(server.openChatStream(eq(new LeaseId("garbled")), any(), any()))
                .thenThrow(
                        new UpstreamRefusedException(
                                UNREADABLE,
                                "Provider nebius error 500",
                                "",
                                null
                        )
                );
        final var limited = chat("X-Lease-Id", "limited");
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).hasValue("7");
        assertThat(limited.body()).isEqualTo(providerBody);
        final var denied = chat("X-Lease-Id", "denied");
        assertThat(denied.status()).isEqualTo(401);
        assertThat(denied.json().path("error").path("message").asString())
                .isEqualTo("Provider nebius error 403");
        assertThat(chat("X-Lease-Id", "rejected").status()).isEqualTo(400);
        assertThat(chat("X-Lease-Id", "unavailable").status()).isEqualTo(503);
        final var garbled = chat("X-Lease-Id", "garbled");
        assertThat(garbled.status()).isEqualTo(502);
        assertThat(garbled.errorType()).isEqualTo("upstream_error");
    }

    /**
     * #116: if a provider stream breaks before DECK has sent anything, the answer is a 502 with JSON, not the stream's
     * headers.
     */
    @Test
    void aStreamThatFailsBeforeSendingAnythingIsA502() throws Exception {
        when(server.openChatStream(any(), any(), any())).thenReturn(out -> {
            throw new UpstreamStreamFailedException("Provider nebius's stream broke off");
        });
        final var response = chat("X-Lease-Id", "lease-1");
        assertThat(response.status()).isEqualTo(502);
        assertThat(response.contentType()).startsWith("application/json");
        assertThat(response.errorType()).isEqualTo("upstream_error");
        assertThat(response.json().path("error").path("message").asString())
                .isEqualTo("Provider nebius's stream broke off");
    }

    /**
     * After an event, the 200 has already been sent. The handler adds nothing to the stream, and the stream just ends.
     */
    @Test
    void aStreamThatFailsAfterAnEventJustEnds() throws Exception {
        when(server.openChatStream(any(), any(), any())).thenReturn(out -> {
            out.write(CHUNK.getBytes(UTF_8));
            out.flush();
            throw new IllegalStateException("broken");
        });
        final var response = sendOutsideTheApi(
                "POST",
                "/v1/chat/completions",
                DECK_KEY,
                CHAT_REQUEST,
                "X-Lease-Id",
                "lease-1"
        );
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(CHUNK);
    }
}
