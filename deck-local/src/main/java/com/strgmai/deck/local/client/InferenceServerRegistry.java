package com.strgmai.deck.local.client;

import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.CREDENTIAL_REJECTED;
import static com.strgmai.deck.local.service.InferenceServerChats.inferenceServerLabel;
import static java.util.Objects.requireNonNull;

import com.strgmai.deck.exception.UpstreamConfigurationException;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.service.InferenceServerChats;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The LOCAL server's chats with its boards' inference servers, whatever API they speak (D405). It reads the engine's key
 * from its key file at each chat, so a replaced key takes effect at the next one, finds the instance's endpoint from the
 * engine's template in the configuration, and hands the chat to the adapter for the chat API the instance's engine
 * speaks. A key the inference server rejects, or one that can't be read, is the
 * deployment's mistake: an {@link UpstreamConfigurationException}, logged for the operator.
 */
@Component
public class InferenceServerRegistry implements InferenceServerChats {
    private static final Logger log = LoggerFactory.getLogger(InferenceServerRegistry.class);

    private final LocalProperties localProperties;
    private final OpenAiCompatibleInferenceServers openAiCompatibleInferenceServers;

    public InferenceServerRegistry(
            final LocalProperties localProperties,
            final OpenAiCompatibleInferenceServers openAiCompatibleInferenceServers
    ) {
        this.localProperties = localProperties;
        this.openAiCompatibleInferenceServers = openAiCompatibleInferenceServers;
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
        final var inferenceKey = inferenceKey(instanceId, workerName, keyFile);
        final var needs = requireNonNull(
                profile.localNeeds(),
                "a chat on the LOCAL server is on a LOCAL profile"
        );
        try {
            return chatApiOf(needs.engine()).openChatStream(
                    localProperties.inferenceServerEndpoint(needs.engine(), address),
                    workerName,
                    inferenceKey,
                    profile,
                    chatRequest
            );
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
                    "%s rejected DECK's key for instance %s"
                            .formatted(inferenceServerLabel(workerName), instanceId),
                    exception
            );
        }
    }

    /**
     * The adapter for the chat API that {@code engine}'s inference servers speak. The switch has no default on purpose:
     * it covers every engine, so a new one doesn't compile until it has an adapter, where a default would let it compile
     * and fail only when a chat arrives. An engine DECK doesn't know never gets here: the database's checks refuse it,
     * and reading a profile maps its engine onto {@link Engine}.
     */
    private InferenceServerChatApi chatApiOf(final Engine engine) {
        return switch (engine) {
            case LLAMA_CPP -> openAiCompatibleInferenceServers;
        };
    }

    /** The engine's key, read from {@code keyFile} at each chat. */
    // TODO(#537): the inference key gets a type of its own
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
        // the JDK refuses a header that can't carry the key, and its exception would hold the key (#599)
        if (!ApiKey.isSendable(key)) {
            log.error(
                    "The inference key file {} for instance {} on worker {} holds a character outside visible ASCII,"
                            + " from ! to ~",
                    keyFile,
                    instanceId,
                    workerName
            );
            throw new UpstreamConfigurationException(
                    "The inference key for instance " + instanceId
                            + " holds a character outside visible ASCII, from ! to ~"
            );
        }
        return key;
    }
}
