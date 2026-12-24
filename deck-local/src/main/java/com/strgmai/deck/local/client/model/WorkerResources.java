package com.strgmai.deck.local.client.model;

import com.strgmai.deck.model.Engine;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.LinkState;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a worker has for models, as its program reports it.
 *
 * @param memoryBytes the GPU memory its models can use
 * @param freeMemory how much of it is free now: none on a full board, and never below none, which worker.yaml rules out
 * @param linkAddress its address on the link between the boards, where its helpers listen
 * @param linkBytesPerSecond the link's speed, measured beforehand
 * @param linkState whether the link is up, so the worker may take a part of a split (D429). A worker before
 *        worker.yaml 0.6.0 doesn't say, and its link reads as up
 * @param storageReadBytesPerSecond how fast its models' drive reads, measured beforehand
 * @param engines the engines it runs, which DECK uses only where the deployment authorizes them too (D421); one this DECK
 *        doesn't know is left out
 * @param configurationRevision its configuration's revision (D426). It changes only when the worker restarts with
 *        changed models or helper arguments. A worker before worker.yaml 0.5.0 reports none
 */
public record WorkerResources(
        long memoryBytes,
        FreeMemoryBytes freeMemory,
        long memoryBandwidthBytesPerSecond,
        double fp16Teraflops,
        IpAddress linkAddress,
        long linkBytesPerSecond,
        LinkState linkState,
        long storageReadBytesPerSecond,
        Set<Engine> engines,
        @Nullable ConfigurationRevision configurationRevision
) {
    public WorkerResources {
        engines = Set.copyOf(engines);
    }
}
