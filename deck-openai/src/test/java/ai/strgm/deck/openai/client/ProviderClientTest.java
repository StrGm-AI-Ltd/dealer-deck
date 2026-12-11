package ai.strgm.deck.openai.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.strgm.deck.exception.ProviderErrorException;
import ai.strgm.deck.exception.ProviderErrorException.Reason;
import ai.strgm.deck.model.ModelProfile;
import ai.strgm.deck.model.ServerType;
import ai.strgm.deck.openai.config.UpstreamProperties;
import ai.strgm.deck.openai.model.UpstreamSettings;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.ModelName;
import ai.strgm.types.ProfileId;
import ai.strgm.types.TokenPrices;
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
    static final WireMockExtension PROVIDER = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    /** The provider's error is reported as unreadable, and keeps the read's failure as its cause. */
    @Test
    void anErrorWhoseBodyBreaksOffIsUnreadableWithTheReadsFailureAsItsCause() {
        // the body promises more than it sends, then the connection closes
        PROVIDER.stubFor(post("/v1/chat/completions").willReturn(aResponse().withStatus(503).withHeader("Content-Length", "1000")
                .withBody("{\"error\": ")));
        final var nebius = new UpstreamSettings(ServerType.EXTERNAL, "nebius", URI.create(PROVIDER.baseUrl() + "/v1"));
        final var providerClient = new ProviderClient(nebius, new UpstreamProperties(2, 1), JSON);
        final var chatRequest = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);
        final var qwen = new ModelProfile(new ProfileId("nebius/Qwen3"), new ModelName("Qwen3"), 32768, null, null, new ModelName("Qwen/Qwen3"),
                TokenPrices.NONE);
        assertThatThrownBy(() -> providerClient.openChatStream("Bearer key", qwen, chatRequest))
                .isInstanceOfSatisfying(ProviderErrorException.class, error -> {
                    assertThat(error.reason()).isEqualTo(Reason.UNREADABLE);
                    assertThat(error.getMessage()).isEqualTo("Provider nebius error 503");
                    assertThat(error.getCause()).isInstanceOf(IOException.class);
                });
    }
}
