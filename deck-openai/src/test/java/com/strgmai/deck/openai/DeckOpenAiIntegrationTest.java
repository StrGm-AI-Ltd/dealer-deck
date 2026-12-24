package com.strgmai.deck.openai;

import com.strgmai.deck.repository.TestDatabaseConfiguration;
import org.springframework.context.annotation.Import;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.lang.System.nanoTime;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.api.contract.ApiContract;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole OpenAI-compatible DECK server, over HTTP, with a stand-in provider (WireMock). The test covers what the
 * server asks the provider, and how the server relays the provider's stream. The test also covers how each of the
 * provider's failures reaches DEALER. Every response that DECK gives is checked against the DECK document.
 */
@SpringBootTest(classes = DeckOpenAiApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "deck.server-name=nebius", "deck.api-key=" + DeckOpenAiIntegrationTest.DECK_KEY})
@Import(TestDatabaseConfiguration.class)
class DeckOpenAiIntegrationTest {
    static final String DECK_KEY = "deck-key-of-at-least-32-characters";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    private static final String CREDENTIAL = "Bearer provider-key";
    /**
     * The provider's name for the model, and its definition's name. The provider's name never leaves DECK, and DECK's
     * chunks carry the definition's name.
     */
    private static final String UPSTREAM_MODEL = "Qwen/Qwen3-30B";
    private static final String DEFINITION = "Qwen3-30B-Instruct";
    private static final String CHUNK = chunk(UPSTREAM_MODEL);
    private static final String USAGE = usage(UPSTREAM_MODEL);
    private static final String DONE = "data: [DONE]\n\n";

    @RegisterExtension
    static final WireMockExtension PROVIDER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /**
     * The provider in the server's settings is the stand-in. The stand-in's address is known only once it has started,
     * so this deployment's first migration is written here. The deployment's profiles come from
     * {@code db/test-profiles}.
     */
    @DynamicPropertySource
    static void theProviderIsTheStandIn(final DynamicPropertyRegistry registry) throws IOException {
        final var settings = Files.createTempDirectory("deck-openai-deployment");
        Files.writeString(
                settings.resolve("V1__deck_settings.sql"),
                "INSERT INTO deck.deck_settings " + "(server_type, currency, upstream_provider, upstream_base_url) " + "VALUES ('EXTERNAL', 'USD', 'nebius', '" + PROVIDER.baseUrl() + "/v1');\n"
        );
        registry.add(
                "deck.deployment-migrations.locations",
                () -> "filesystem:" + settings + ",classpath:db/test-profiles"
        );
    }

    @LocalServerPort
    private int port;

    private String leaseId = "";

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

    private Response send(
            final String method,
            final String path,
            final @Nullable String body,
            final String... headers
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + DECK_KEY);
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
        ApiContract.DECK.assertResponse(
                method,
                path,
                response.status(),
                response.contentType(),
                response.body().isEmpty() ? null : response.body()
        );
        return response;
    }

    private Response chat() throws IOException, InterruptedException {
        return send(
                "POST",
                "/v1/chat/completions",
                "{\"model\": \"nebius/Qwen3-30B\", \"stream\": true, \"temperature\": 0.2, \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                "X-Lease-Id",
                leaseId,
                "X-Provider-Authorization",
                CREDENTIAL
        );
    }

    private static void providerAnswers(final ResponseDefinitionBuilder response) {
        PROVIDER.stubFor(post("/v1/chat/completions").willReturn(response));
    }

    private static ResponseDefinitionBuilder events(final String body) {
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(body);
    }

    @BeforeEach
    void aSessionHoldsALease() throws Exception {
        final var lease = send(
                "POST",
                "/leases",
                "{\"profileId\": \"nebius/Qwen3-30B\", \"sessionRef\": \"agent-a/s-" + nanoTime() + "\"}"
        );
        assertThat(lease.status()).isEqualTo(201);
        leaseId = lease.json().path("id").asString();
    }

    @Test
    void theProfilesAreTheDeploymentsOnTheProvider() throws Exception {
        final var profile = send("GET", "/model-profiles", null).json().path("profiles").get(0);
        assertThat(profile.path("id").asString()).isEqualTo("nebius/Qwen3-30B");
        assertThat(profile.path("model").asString()).isEqualTo("Qwen3-30B-Instruct");
        assertThat(profile.path("provider").asString()).isEqualTo("nebius");
        assertThat(profile.path("quantization").path("format").isMissingNode()).isTrue();
        assertThat(profile.path("prices").path("cachedInputPerMTok").asDouble()).isEqualTo(0.05);
        assertThat(profile.path("maxLeases").isNull()).isTrue();
    }

    private static String chunk(final String modelName) {
        return "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + modelName + "\"," + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n";
    }

    private static String usage(final String modelName) {
        return "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + modelName + "\",\"choices\":[]," + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"total_tokens\":1500,\"prompt_tokens_details\":{\"cached_tokens\":200}}}\n\n";
    }

    /** DECK asks for the provider's name for the model, and relays the chunks under the definition's name. */
    @Test
    void aCompletionIsAskedOfTheProviderForTheUpstreamModelAndRelayed() throws Exception {
        providerAnswers(events(CHUNK + USAGE + DONE));
        final var response = chat();
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body())
                .isEqualTo(chunk(DEFINITION) + usage(DEFINITION) + DONE)
                .doesNotContain(UPSTREAM_MODEL);
        PROVIDER.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo(CREDENTIAL))
                .withRequestBody(matchingJsonPath("$.model", equalTo(UPSTREAM_MODEL)))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.stream_options.include_usage", equalTo("true")))
                .withRequestBody(matchingJsonPath("$.temperature", equalTo("0.2"))));
        final var usage = send("GET", "/leases/" + leaseId, null).json().path("usage");
        assertThat(usage.path("promptTokens").asLong()).isEqualTo(1000);
        assertThat(usage.path("estimated").asBoolean()).isFalse();
        assertThat(send("GET", "/metrics/state", null).json().path("spendUsd").asDouble())
                .isPositive();
    }

    /** The provider's refusal keeps its body and Retry-After, under the status that its reason maps to. */
    @Test
    void theProvidersRefusalsMapToTheirStatuses() throws Exception {
        final var rateLimit = "{\"error\": {\"message\": \"Rate limit reached\", \"type\": \"rate_limit\"}}";
        providerAnswers(
                aResponse()
                        .withStatus(429)
                        .withHeader("Retry-After", "7")
                        .withHeader("Content-Type", "application/json")
                        .withBody(rateLimit)
        );
        final var limited = chat();
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.headers().firstValue("Retry-After")).hasValue("7");
        assertThat(limited.body()).isEqualTo(rateLimit);
        for (final var providerStatus : new int[] {401, 403}) {
            providerAnswers(aResponse().withStatus(providerStatus));
            assertThat(chat().status()).as("provider %s", providerStatus).isEqualTo(401);
        }
        for (final var providerStatus : new int[] {400, 404, 422}) {
            providerAnswers(aResponse().withStatus(providerStatus));
            assertThat(chat().status()).as("provider %s", providerStatus).isEqualTo(400);
        }
        for (final var providerStatus : new int[] {500, 599}) {
            providerAnswers(aResponse().withStatus(providerStatus));
            final var unavailable = chat();
            assertThat(unavailable.status()).as("provider %s", providerStatus).isEqualTo(503);
            assertThat(unavailable.json().path("error").path("message").asString())
                    .isEqualTo("Provider nebius error " + providerStatus);
        }
    }

    /** A dropped connection isn't a timeout: a 502, not a 504. */
    @Test
    void aProviderThatDropsTheConnectionIsUnreachable() throws Exception {
        providerAnswers(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));
        final var response = chat();
        assertThat(response.status()).isEqualTo(502);
        assertThat(response.errorType()).isEqualTo("upstream_error");
        assertThat(response.json().path("error").path("message").asString())
                .startsWith("Provider nebius unreachable: ")
                .doesNotContain("I/O error on POST request");
    }

    /** #116: a provider answer with no events is a completion that never came: a 502, before anything was sent. */
    @Test
    void aProviderAnswerWithoutEventsIsA502() throws Exception {
        providerAnswers(
                aResponse().withStatus(200).withHeader("Content-Type", "text/event-stream")
        );
        final var response = chat();
        assertThat(response.status()).isEqualTo(502);
        assertThat(response.json().path("error").path("message").asString())
                .isEqualTo("Provider nebius's stream ended before the completion did");
    }

    /** #116: a provider stream that ends without [DONE] ends with DECK's error event. */
    @Test
    void aProviderStreamThatEndsEarlyEndsWithAnErrorEvent() throws Exception {
        providerAnswers(events(CHUNK));
        final var response = chat();
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body())
                .startsWith(chunk(DEFINITION))
                .contains("\"type\":\"upstream_error\"")
                .doesNotContain("[DONE]");
    }
}
