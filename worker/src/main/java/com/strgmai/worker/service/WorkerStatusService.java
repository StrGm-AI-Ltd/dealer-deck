package com.strgmai.worker.service;

import static java.lang.Long.parseLong;
import static java.lang.Math.max;
import static java.lang.Math.min;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.Engine;
import com.strgmai.worker.model.WorkerResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * What the worker has to offer: the figures its configuration holds, measured beforehand, and its GPU's free memory
 * now. That's its memory less what the configured files say is in use, and, where the CPU shares the memory, no more
 * than the system has available: the GPU's counters don't see what the system and llama.cpp's host buffers use.
 */
@Service
public class WorkerStatusService {
    private static final Logger log = LoggerFactory.getLogger(WorkerStatusService.class);
    private static final String MEMORY_AVAILABLE = "MemAvailable:";
    private static final long BYTES_PER_KIB = 1024;

    private final WorkerProperties properties;

    public WorkerStatusService(final WorkerProperties properties) {
        this.properties = properties;
    }

    public WorkerResources resources() {
        final var gpu = properties.gpu();
        final var usedMemoryBytes = gpu.usedMemoryFiles().stream()
                .mapToLong(WorkerStatusService::bytesIn)
                .sum();
        final var freeOnTheGpu = max(0, gpu.memoryBytes() - usedMemoryBytes);
        final var freeMemoryBytes = gpu.memInfoFile() == null ? freeOnTheGpu : min(freeOnTheGpu, availableBytes(gpu.memInfoFile()));
        log.debug(
                "Free memory: {} bytes of {} ({} in use on the GPU, {} free by its counters)",
                freeMemoryBytes,
                gpu.memoryBytes(),
                usedMemoryBytes,
                freeOnTheGpu
        );
        return new WorkerResources(
                gpu.memoryBytes(),
                freeMemoryBytes,
                gpu.memoryBandwidthBytesPerSecond(),
                gpu.fp16Teraflops(),
                properties.link().address(),
                properties.link().bytesPerSecond(),
                properties.storageReadBytesPerSecond(),
                // llama.cpp, the engine every worker's configuration has; each model's engine comes with #204 (v0.7)
                List.of(Engine.LLAMA_CPP)
        );
    }

    /** A count of bytes, as a file such as amdgpu's {@code mem_info_gtt_used} holds it. */
    private static long bytesIn(final Path file) {
        try {
            return parseLong(Files.readString(file).strip());
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The GPU's memory in use can't be read from " + file,
                    exception
            );
        }
    }

    /** The memory the system has available, from {@code /proc/meminfo}'s {@code MemAvailable} line, in KiB there. */
    private static long availableBytes(final Path memInfoFile) {
        try (var lines = Files.lines(memInfoFile)) {
            return lines.filter(line -> line.startsWith(MEMORY_AVAILABLE))
                    .map(line -> line.substring(MEMORY_AVAILABLE.length()).strip().split("\\s+")[0])
                    .mapToLong(kibibytes -> parseLong(kibibytes) * BYTES_PER_KIB)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "%s has no %s line".formatted(memInfoFile, MEMORY_AVAILABLE)
                    ));
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The system's available memory can't be read from " + memInfoFile,
                    exception
            );
        }
    }
}
