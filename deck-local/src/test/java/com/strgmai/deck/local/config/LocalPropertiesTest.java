package com.strgmai.deck.local.config;

import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.Engine;
import com.strgmai.types.InferenceServerAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/** Where each engine's inference servers answer chats is the deployment's: checked when the server starts. */
class LocalPropertiesTest {
    private static LocalProperties withEndpoints(final Map<Engine, String> inferenceServerEndpoints) {
        final var aSecond = Duration.ofSeconds(1);
        return new LocalProperties(
                aSecond,
                aSecond,
                aSecond,
                aSecond,
                aSecond,
                aSecond,
                aSecond,
                aSecond,
                DataSize.ofGigabytes(1),
                inferenceServerEndpoints
        );
    }

    @Test
    void anInstancesEndpointIsItsEnginesTemplateWithItsAddress() {
        final var properties = withEndpoints(Map.of(LLAMA_CPP, "https://{address}/llama/v1"));

        assertThat(properties.inferenceServerEndpoint(LLAMA_CPP, new InferenceServerAddress("192.0.2.11:8100")))
                .isEqualTo(URI.create("https://192.0.2.11:8100/llama/v1"));
    }

    @Test
    void everyEngineNeedsAnEndpoint() {
        assertThatThrownBy(() -> withEndpoints(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("deck.local.inference-server-endpoints has none for [LLAMA_CPP]");
    }

    @Test
    void anEndpointNeedsThePlaceForTheAddress() {
        assertThatThrownBy(() -> withEndpoints(Map.of(LLAMA_CPP, "http://192.0.2.11:8100/v1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("deck.local.inference-server-endpoints.LLAMA_CPP has no {address}");
    }

    @Test
    void anEndpointThatCantBeAUriFailsWhenTheServerStarts() {
        assertThatThrownBy(() -> withEndpoints(Map.of(LLAMA_CPP, "http://{address}/a path")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
