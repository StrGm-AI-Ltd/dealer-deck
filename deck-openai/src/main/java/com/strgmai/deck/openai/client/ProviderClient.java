package com.strgmai.deck.openai.client;

import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.openai.config.UpstreamProperties;
import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.openai.client.OpenAiChatClient;
import com.strgmai.types.ChatRequest;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The client of the OpenAI-compatible provider in the server's settings. It holds one {@link OpenAiChatClient}, built
 * from the provider's address and the server's timeouts. It opens a profile's chat with that client, under the
 * provider's name for the profile's model. It goes through the adapter for OpenAI's chat API (D405).
 */
@Component
public class ProviderClient {
    private final OpenAiChatClient chatClient;

    public ProviderClient(
            final UpstreamSettings upstreamSettings,
            final UpstreamProperties upstreamProperties,
            final ObjectMapper mapper
    ) {
        this.chatClient = new OpenAiChatClient(
                providerLabel(upstreamSettings),
                upstreamSettings.baseUrl(),
                Duration.ofSeconds(upstreamProperties.connectTimeoutSeconds()),
                Duration.ofSeconds(upstreamProperties.chatIdleSeconds()),
                Duration.ofMinutes(upstreamProperties.chatMaxMinutes()),
                mapper
        );
    }

    /** How errors name the provider, for example "Provider nebius". */
    public static String providerLabel(final UpstreamSettings upstreamSettings) {
        return "Provider " + upstreamSettings.provider();
    }

    /**
     * Opens a streamed chat completion of {@code profile}'s model, with the credential that DEALER forwarded. The
     * request names the model by the provider's name for it. The completion's events name the model by its definition's
     * name, never the provider's. Close the stream once it's read.
     */
    public UpstreamChatStream openChatStream(
            final String providerAuthorization,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        return OpenAiCompatibleChatStream.open(() -> chatClient.openChatStream(
                providerAuthorization,
                profile.upstreamModelName(),
                profile.modelName(),
                chatRequest
        ));
    }
}
