package com.strgmai.worker.service;

import static java.lang.Math.max;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.WorkerResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.stereotype.Service;

/**
 * What the worker has to offer: the figures its configuration holds, measured beforehand, and its GPU's free memory
 * now, which is its memory less what the configured files say is in use.
 */
@Service
public class WorkerStatusService {
    private final WorkerProperties properties;

    public WorkerStatusService(final WorkerProperties properties) {
        this.properties = properties;
    }

    public WorkerResources resources() {
        final var gpu = properties.gpu();
        final var usedMemoryBytes = gpu.usedMemoryFiles().stream()
                .mapToLong(WorkerStatusService::bytesIn)
                .sum();
        return new WorkerResources(gpu.memoryBytes(), max(0, gpu.memoryBytes() - usedMemoryBytes), gpu.memoryBandwidthBytesPerSecond(),
                gpu.fp16Teraflops(), properties.link().address(), properties.link().bytesPerSecond(), properties.storageReadBytesPerSecond());
    }

    /** A count of bytes, as a file such as amdgpu's {@code mem_info_gtt_used} holds it. */
    private static long bytesIn(final Path file) {
        try {
            return Long.parseLong(Files.readString(file).strip());
        } catch (IOException exception) {
            throw new UncheckedIOException("The GPU's memory in use can't be read from " + file, exception);
        }
    }
}
