package com.strgmai.deck.openai.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.exception.ProviderErrorException.Reason.UNREADABLE;
import static com.strgmai.deck.model.ServerType.EXTERNAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.exception.ProviderErrorException;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.openai.config.UpstreamProperties;
import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.io.IOException;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

/** What only a provider that misbehaves shows: an error response whose body can't be read. */
class ProviderClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @RegisterExtension
    static final WireMockExtension PROVIDER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    /** The provider's error is reported as unreadable, and keeps the read's failure as its cause. */
    @Test
    void anErrorWhoseBodyBreaksOffIsUnreadableWithTheReadsFailureAsItsCause() {
        // the body promises more than it sends, then the connection closes
        PROVIDER.stubFor(
                post("/v1/chat/completions")
                        .willReturn(
                                aResponse()
                                        .withStatus(503)
                                        .withHeader("Content-Length", "1000")
                                        .withBody("{\"error\": ")
                        )
        );
        final var nebius = new UpstreamSettings(
                EXTERNAL,
                "nebius",
                URI.create(PROVIDER.baseUrl() + "/v1")
        );
        final var providerClient = new ProviderClient(nebius, new UpstreamProperties(2, 1), JSON);
        final var chatRequest = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);
        final var qwen = new ModelProfile(
                new ModelProfileId("nebius/Qwen3"),
                new ModelName("Qwen3"),
                32768,
                null,
                null,
                new ModelName("Qwen/Qwen3"),
                TokenPrices.NONE,
                null
        );
        assertThatThrownBy(() -> providerClient.openChatStream("Bearer key", qwen, chatRequest))
                .isInstanceOfSatisfying(ProviderErrorException.class, error -> {
                    assertThat(error.reason()).isEqualTo(UNREADABLE);
                    assertThat(error.getMessage()).isEqualTo("Provider nebius error 503");
                    assertThat(error.getCause()).isInstanceOf(IOException.class);
                });
    }
}
