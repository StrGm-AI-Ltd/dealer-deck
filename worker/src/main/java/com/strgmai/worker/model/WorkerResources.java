package com.strgmai.worker.model;

import com.strgmai.types.IpAddress;
import java.util.List;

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
        List<Engine> engines
) {
    public WorkerResources {
        engines = List.copyOf(engines);
    }
}
