package com.strgmai.worker.service;

import static com.strgmai.worker.api.model.InferenceEngine.LLAMA_CPP;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.exception.LinkDownException.whyDown;
import static java.lang.Long.parseLong;
import static java.lang.Math.max;
import static java.lang.Math.min;

import com.strgmai.types.ConfigurationRevision;
import com.strgmai.worker.api.model.LinkState;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.WorkerResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * What the worker has to offer: the figures that its configuration holds, and its GPU's free memory now. The figures
 * were measured beforehand. The free memory is the GPU's memory less what the configured files say is in use. Where the
 * CPU shares the memory, the free memory is also no more than the system has available. The cap is needed because the
 * GPU's counters don't include what the system and llama.cpp's host buffers use.
 *
 * <p>It also reports its configuration's revision, worked out once, when the worker starts, since the worker reads its
 * configuration only then (D426). And it reports whether its link is up, read again at each reading (D429).
 */
@Service
public class WorkerStatusService {
    private static final Logger log = LoggerFactory.getLogger(WorkerStatusService.class);
    private static final String MEMORY_AVAILABLE = "MemAvailable:";
    private static final long BYTES_PER_KIB = 1024;

    private final WorkerProperties properties;
    private final HostInterfaces hostInterfaces;
    private final ConfigurationRevision configurationRevision;
    /**
     * The link's state at the last reading, so that only a change is logged. Two status requests may read at once, and
     * {@code getAndSet} logs each change once.
     */
    private final AtomicReference<LinkState> lastLinkState;

    public WorkerStatusService(
            final WorkerProperties properties,
            final HostInterfaces hostInterfaces
    ) {
        this.properties = properties;
        this.hostInterfaces = hostInterfaces;
        this.configurationRevision = ConfigurationRevisions.revisionOf(
                properties.models(),
                properties.llamaCpp().helperArgs()
        );
        log.info(
                "Configuration revision {}: the hash of the models and the helpers' arguments that starts depend on",
                configurationRevision
        );
        final var linkState = hostInterfaces.linkStateOf(properties.link().address());
        this.lastLinkState = new AtomicReference<>(linkState);
        if (linkState == DOWN) {
            log.warn(
                    "Link address {} is down: it {}, so this worker takes no part in a split",
                    properties.link().address(),
                    whyDown(properties.link().address())
            );
        } else {
            log.info("Link address {} is up", properties.link().address());
        }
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
                linkState(),
                properties.storageReadBytesPerSecond(),
                // TODO(#204): the engines that the worker runs, once QuarkStar is an engine beside llama.cpp
                Set.of(LLAMA_CPP),
                configurationRevision
        );
    }

    /** Whether the link's address is on an interface that is up now, logged when it changes. */
    private LinkState linkState() {
        final var linkState = hostInterfaces.linkStateOf(properties.link().address());
        final var previousLinkState = lastLinkState.getAndSet(linkState);
        if (previousLinkState == linkState) {
            return linkState;
        }
        if (linkState == DOWN) {
            log.warn(
                    "Link address {} is now down, after up: it {}, so this worker takes no part in a split",
                    properties.link().address(),
                    whyDown(properties.link().address())
            );
        } else {
            log.info("Link address {} is now up, after down", properties.link().address());
        }
        return linkState;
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

    /**
     * The memory that the system has available. It comes from the {@code MemAvailable} line of {@code /proc/meminfo},
     * which gives the value in KiB.
     */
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
