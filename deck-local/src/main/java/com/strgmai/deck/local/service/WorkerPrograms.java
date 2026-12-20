package com.strgmai.deck.local.service;

import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.Worker;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.ModelInstanceId;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What the LOCAL server asks of its workers' programs. Each method throws {@link WorkerUnavailableException} when the
 * worker can't answer.
 */
public interface WorkerPrograms {
    /** Every inference server {@code worker} runs, starting or stopping. */
    List<InferenceServer> inferenceServerInstances(Worker worker);

    /** The inference server {@code worker} runs for model instance {@code instanceId}, if it runs one. */
    Optional<InferenceServer> inferenceServerInstance(Worker worker, ModelInstanceId instanceId);

    /** Starts an inference server on {@code worker} for model instance {@code instanceId}, without waiting for it to load. */
    InferenceServer startInferenceServerInstance(
            Worker worker,
            ModelInstanceId instanceId,
            InferenceServerStartRequest startRequest
    );

    /** Stops {@code worker}'s inference server for model instance {@code instanceId}, if it runs one, without waiting. */
    void stopInferenceServerInstance(Worker worker, ModelInstanceId instanceId);

    /** The GPU memory no instance on {@code worker} uses now, as its program measures it: none on a full board. */
    FreeMemoryBytes freeMemory(Worker worker);

    /** The engines {@code worker}'s program runs, as its status reports them (D421). */
    Set<Engine> engines(Worker worker);

    /** The models in {@code worker}'s configuration, and those whose files are present on its disk now (#460). */
    WorkerModelFiles modelFiles(Worker worker);
}
