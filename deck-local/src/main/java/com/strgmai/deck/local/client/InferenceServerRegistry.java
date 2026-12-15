package com.strgmai.deck.local.client;

import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.util.AuthorizationHeaders.forApiKey;

import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamConfigurationException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.openai.client.OpenAiChatClient;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The LOCAL server's chats with its boards' inference servers. llama.cpp runs them, and they speak OpenAI's chat API, so
 * the chats go through that API's adapter (D405): one {@link OpenAiChatClient} per address, with the engine's key read
 * from its key file at each chat, so a replaced key takes effect at the next one. A key the inference server rejects, or
 * one that can't be read, is the deployment's mistake: an {@link UpstreamConfigurationException}, logged for the
 * operator.
 */
@Component
public class InferenceServerRegistry implements InferenceServerChats {
    private static final Logger log = LoggerFactory.getLogger(InferenceServerRegistry.class);

    private final LocalProperties localProperties;
    private final ObjectMapper mapper;
    private final Map<InferenceServerAddress, OpenAiChatClient> clients = new ConcurrentHashMap<>();

    public InferenceServerRegistry(
            final LocalProperties localProperties,
            final ObjectMapper mapper
    ) {
        this.localProperties = localProperties;
        this.mapper = mapper;
    }

    @Override
    public UpstreamChatStream openChatStream(
            final ModelInstanceId instanceId,
            final WorkerName workerName,
            final InferenceServerAddress address,
            final Path keyFile,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        final var authorization = forApiKey(inferenceKey(instanceId, workerName, keyFile));
        final var chatClient = clients.computeIfAbsent(address, newAddress -> clientOf(newAddress, workerName));
        try {
            return OpenAiCompatibleChatStream.open(() -> chatClient.openChatStream(
                    authorization,
                    profile.upstreamModelName(),
                    profile.modelName(),
                    chatRequest
            ));
        } catch (UpstreamRefusedException exception) {
            if (exception.reason() != CREDENTIAL_REJECTED) {
                throw exception;
            }
            log.error(
                    "Inference server {} of instance {} on worker {} rejected the key in {}",
                    address,
                    instanceId,
                    workerName,
                    keyFile
            );
            throw new UpstreamConfigurationException(
                    InferenceServerChats.inferenceServerLabel(workerName) + " rejected DECK's key for instance "
                            + instanceId,
                    exception
            );
        }
    }

    /**
     * A client of the inference server at {@code address}, on worker {@code workerName}, whose chats are under its
     * {@code /v1}. Its errors name the worker, not the address, which is always that worker's.
     */
    private OpenAiChatClient clientOf(
            final InferenceServerAddress address,
            final WorkerName workerName
    ) {
        return new OpenAiChatClient(
                InferenceServerChats.inferenceServerLabel(workerName),
                URI.create("http://" + address + "/v1"),
                localProperties.workerConnectTimeout(),
                localProperties.chatTimeout(),
                mapper
        );
    }

    /** The engine's key, read from {@code keyFile} at each chat. */
    private static String inferenceKey(
            final ModelInstanceId instanceId,
            final WorkerName workerName,
            final Path keyFile
    ) {
        final String key;
        try {
            key = Files.readString(keyFile).strip();
        } catch (IOException exception) {
            log.error(
                    "The inference key file {} for instance {} on worker {} can't be read",
                    keyFile,
                    instanceId,
                    workerName,
                    exception
            );
            throw new UpstreamConfigurationException(
                    "The inference key for instance " + instanceId + " can't be read",
                    exception
            );
        }
        if (key.isEmpty()) {
            log.error(
                    "The inference key file {} for instance {} on worker {} is empty",
                    keyFile,
                    instanceId,
                    workerName
            );
            throw new UpstreamConfigurationException(
                    "The inference key for instance " + instanceId + " is empty"
            );
        }
        return key;
    }
}
