package com.strgmai.worker.model;

import com.strgmai.types.IpAddress;

/**
 * What the worker has to offer now: its GPU's memory, free memory, bandwidth and performance, its inference link,
 * and how fast its storage reads.
 */
public record WorkerResources(
        long memoryBytes,
        long freeMemoryBytes,
        long memoryBandwidthBytesPerSecond,
        double fp16Teraflops,
        IpAddress linkAddress,
        long linkBytesPerSecond,
        long storageReadBytesPerSecond
) {}
