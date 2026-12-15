package com.strgmai.deck.local.client;

import static com.strgmai.deck.local.client.InferenceServerChats.inferenceServerLabel;
import static com.strgmai.util.AuthorizationHeaders.forApiKey;

import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.openai.client.OpenAiChatClient;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Inference servers that speak OpenAI's chat API, as llama.cpp's does: one {@link OpenAiChatClient} per address, with the
 * engine's key as a bearer token, through the adapter for that API (D405).
 */
@Component
public class OpenAiCompatibleInferenceServers implements InferenceServerChatApi {
    private final LocalProperties localProperties;
    private final ObjectMapper mapper;
    private final Map<InferenceServerAddress, OpenAiChatClient> chatClients =
            new ConcurrentHashMap<>();

    public OpenAiCompatibleInferenceServers(
            final LocalProperties localProperties,
            final ObjectMapper mapper
    ) {
        this.localProperties = localProperties;
        this.mapper = mapper;
    }

    @Override
    public UpstreamChatStream openChatStream(
            final InferenceServerAddress address,
            final WorkerName workerName,
            final String inferenceKey,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        final var chatClient = chatClients.computeIfAbsent(
                address,
                newAddress -> chatClientOf(newAddress, workerName)
        );
        return OpenAiCompatibleChatStream.open(() -> chatClient.openChatStream(
                forApiKey(inferenceKey),
                profile.upstreamModelName(),
                profile.modelName(),
                chatRequest
        ));
    }

    /**
     * A client of the inference server at {@code address}, on worker {@code workerName}, whose chats are under its
     * {@code /v1}. Its errors name the worker, not the address, which is always that worker's.
     */
    private OpenAiChatClient chatClientOf(
            final InferenceServerAddress address,
            final WorkerName workerName
    ) {
        return new OpenAiChatClient(
                inferenceServerLabel(workerName),
                URI.create("http://" + address + "/v1"),
                localProperties.workerConnectTimeout(),
                localProperties.chatIdleTimeout(),
                localProperties.chatMaxDuration(),
                mapper
        );
    }
}
