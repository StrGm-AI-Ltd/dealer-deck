package com.strgmai.deck.local.client.model;

import com.strgmai.types.IpAddress;

/**
 * What a worker has for models, as its program reports it.
 *
 * @param memoryBytes the GPU memory its models can use
 * @param freeMemoryBytes how much of it is free now
 * @param linkAddress its address on the link between the boards, where its helpers listen
 * @param linkBytesPerSecond the link's speed, measured beforehand
 * @param storageReadBytesPerSecond how fast its models' drive reads, measured beforehand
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
