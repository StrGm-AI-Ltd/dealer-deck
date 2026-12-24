package com.strgmai.deck.local.client;

import static com.strgmai.deck.local.service.InferenceServerChats.inferenceServerLabel;
import static com.strgmai.util.AuthorizationHeaders.forBoardKey;

import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.openai.client.OpenAiChatClient;
import com.strgmai.types.ChatRequest;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Inference servers that speak OpenAI's chat API, as llama.cpp's does: one {@link OpenAiChatClient} per endpoint, with
 * the engine's key as a bearer token, through the adapter for that API (D405). The endpoint, its scheme and its path
 * come from the deployment's configuration ({@code deck.local.inference-server-endpoints}).
 */
@Component
public class OpenAiCompatibleInferenceServers implements InferenceServerChatApi {
    private final LocalProperties localProperties;
    private final ObjectMapper mapper;
    private final Map<URI, OpenAiChatClient> chatClients = new ConcurrentHashMap<>();

    public OpenAiCompatibleInferenceServers(
            final LocalProperties localProperties,
            final ObjectMapper mapper
    ) {
        this.localProperties = localProperties;
        this.mapper = mapper;
    }

    @Override
    public UpstreamChatStream openChatStream(
            final URI endpoint,
            final WorkerName workerName,
            final String inferenceKey,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        final var chatClient = chatClients.computeIfAbsent(
                endpoint,
                newEndpoint -> chatClientOf(newEndpoint, workerName)
        );
        return OpenAiCompatibleChatStream.open(() -> chatClient.openChatStream(
                forBoardKey(inferenceKey),
                profile.upstreamModelName(),
                profile.modelName(),
                chatRequest
        ));
    }

    /**
     * A client of the inference server whose chats are at {@code endpoint}, on worker {@code workerName}. Its errors name
     * the worker, not the endpoint, whose address is always that worker's.
     */
    private OpenAiChatClient chatClientOf(
            final URI endpoint,
            final WorkerName workerName
    ) {
        return new OpenAiChatClient(
                inferenceServerLabel(workerName),
                endpoint,
                localProperties.workerConnectTimeout(),
                localProperties.chatIdleTimeout(),
                localProperties.chatMaxDuration(),
                mapper
        );
    }
}
