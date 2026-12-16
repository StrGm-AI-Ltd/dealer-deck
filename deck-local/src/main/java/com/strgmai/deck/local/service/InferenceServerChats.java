package com.strgmai.deck.local.service;

import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import java.nio.file.Path;

/**
 * The LOCAL server's port to the inference servers on its boards: chats with them. Its adapter, for the chat API an
 * engine's servers speak, is in the client package (D405).
 */
public interface InferenceServerChats {
    /**
     * How errors name the inference server on worker {@code workerName}, e.g. "Inference server on worker board-1". Never
     * its address: DEALER passes DECK's errors on to its clients, who mustn't learn the boards' addresses.
     */
    static String inferenceServerLabel(final WorkerName workerName) {
        return "Inference server on worker " + workerName;
    }

    /**
     * Opens a streamed chat completion of {@code profile}'s model with the inference server of instance
     * {@code instanceId}, which answers at {@code address} on worker {@code workerName}, with the key read from
     * {@code keyFile}. Its events name the model by its definition's name. Close the stream once it's read.
     */
    UpstreamChatStream openChatStream(
            ModelInstanceId instanceId,
            WorkerName workerName,
            InferenceServerAddress address,
            Path keyFile,
            ModelProfile profile,
            ChatRequest chatRequest
    );
}
