package com.strgmai.deck.local.client;

import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.types.ChatRequest;
import java.net.URI;

/**
 * The chat API that one kind of inference server speaks, as an adapter (D405): it opens a chat in that API, presents the
 * engine's key as the API expects, and turns the server's events and failures into DECK's own. The LOCAL server picks
 * one by the engine its instance runs, so DECK's chats with the boards aren't tied to any vendor's API.
 */
public interface InferenceServerChatApi {
    /**
     * Opens a streamed chat completion of {@code profile}'s model with the inference server whose chats are at
     * {@code endpoint}, the deployment's template for the engine filled with the instance's address, on worker
     * {@code workerName}, with the engine's key {@code inferenceKey}. Its events name the model by its definition's name.
     * Close the stream once it's read.
     */
    UpstreamChatStream openChatStream(
            URI endpoint,
            WorkerName workerName,
            String inferenceKey,
            ModelProfile profile,
            ChatRequest chatRequest
    );
}
