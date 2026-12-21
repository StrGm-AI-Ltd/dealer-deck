package com.strgmai.worker.model;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InferenceEngine;
import java.util.Set;

/**
 * What the worker has to offer now: its GPU's memory, free memory, bandwidth and performance, its inference link,
 * how fast its storage reads, and the engines it runs (D421).
 */
public record WorkerResources(
        long memoryBytes,
        long freeMemoryBytes,
        long memoryBandwidthBytesPerSecond,
        double fp16Teraflops,
        IpAddress linkAddress,
        long linkBytesPerSecond,
        long storageReadBytesPerSecond,
        Set<InferenceEngine> engines
) {
    public WorkerResources {
        engines = Set.copyOf(engines);
    }
}
