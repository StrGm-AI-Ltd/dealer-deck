package com.strgmai.deck.local.service;

import com.strgmai.deck.upstream.client.OpenAiCompatibleChatStream;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.local.client.InferenceServerChats;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.openai.client.OpenAiChatStreams;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** The boards' inference servers, simulated: each chat gets {@link #ANSWER}, and where it went is kept. */
final class FakeInferenceServerChats implements InferenceServerChats {
    /** Every chat's answer: one chunk, then the end of a successful completion. */
    static final String ANSWER = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\ndata: [DONE]\n\n";

    /** Where a chat went: an instance's inference server, on its worker, with its engine's key file. */
    record ChatTarget(
            ModelInstanceId instanceId,
            WorkerName workerName,
            InferenceServerAddress address,
            Path keyFile,
            ModelProfileId profileId
    ) {}

    private final List<ChatTarget> chatTargets = new CopyOnWriteArrayList<>();

    @Override
    public UpstreamChatStream openChatStream(
            final ModelInstanceId instanceId,
            final WorkerName workerName,
            final InferenceServerAddress address,
            final Path keyFile,
            final ModelProfile profile,
            final ChatRequest chatRequest
    ) {
        chatTargets.add(new ChatTarget(instanceId, workerName, address, keyFile, profile.id()));
        return OpenAiCompatibleChatStream.open(() -> OpenAiChatStreams.of(ANSWER));
    }

    List<ChatTarget> chatTargets() {
        return List.copyOf(chatTargets);
    }
}
