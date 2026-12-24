package com.strgmai.worker.model;

import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InferenceEngine;
import com.strgmai.worker.api.model.LinkState;
import java.util.Set;

/**
 * What the worker has to offer now:
 * <ul>
 * <li>its GPU's memory, free memory, bandwidth and performance;</li>
 * <li>its inference link, and whether the link is up (D429);</li>
 * <li>how fast its storage reads;</li>
 * <li>the engines that it runs (D421);</li>
 * <li>its configuration's revision, which changes only when it restarts with changed models or helper arguments
 * (D426).</li>
 * </ul>
 */
public record WorkerResources(
        long memoryBytes,
        long freeMemoryBytes,
        long memoryBandwidthBytesPerSecond,
        double fp16Teraflops,
        IpAddress linkAddress,
        long linkBytesPerSecond,
        LinkState linkState,
        long storageReadBytesPerSecond,
        Set<InferenceEngine> engines,
        ConfigurationRevision configurationRevision
) {
    public WorkerResources {
        engines = Set.copyOf(engines);
    }
}
