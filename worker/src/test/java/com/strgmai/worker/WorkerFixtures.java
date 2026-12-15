package com.strgmai.worker;

import com.strgmai.types.IpAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.Link;
import com.strgmai.worker.config.WorkerProperties.LlamaCpp;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** A worker's configuration for the tests: two models, ports from 8100 and from 50052, and its files under {@code directory}. */
public final class WorkerFixtures {
    public static final WorkerModelName QWEN_8B = new WorkerModelName("qwen3-8b");
    /** The most context the worker's configuration lets a main instance of Qwen3-8B hold. */
    public static final int QWEN_8B_MAX_CONTEXT = 32768;
    public static final WorkerModelName QWEN_35B = new WorkerModelName("qwen4-35b-a3b");
    public static final IpAddress HOST = new IpAddress("192.0.2.11");
    public static final IpAddress LINK_ADDRESS = new IpAddress("10.0.0.1");
    public static final int FIRST_MAIN_PORT = 8100;
    public static final int FIRST_HELPER_PORT = 50052;
    public static final long GPU_MEMORY_BYTES = 16_294_871_040L;

    private WorkerFixtures() {}

    public static WorkerProperties properties(final Path directory) {
        return properties(
                directory,
                new PortRange(FIRST_MAIN_PORT, FIRST_MAIN_PORT + 9),
                List.of(directory.resolve("mem_info_gtt_used")),
                null
        );
    }

    public static WorkerProperties properties(
            final Path directory,
            final PortRange mainPorts,
            final List<Path> usedMemoryFiles,
            final @Nullable Path memInfoFile
    ) {
        return new WorkerProperties(directory.resolve("worker.key"), directory.resolve("inference.key"), HOST,
                new Link(LINK_ADDRESS, 662_500_000L),
                new Gpu(GPU_MEMORY_BYTES, 448_000_000_000L, 14.0, usedMemoryFiles, memInfoFile),
                1_500_000_000L,
                new LlamaCpp(Path.of("/opt/llama/llama-server"), Path.of("/opt/llama/rpc-server"), Path.of("/opt/llama"), List.of("setsid")),
                mainPorts, new PortRange(FIRST_HELPER_PORT, FIRST_HELPER_PORT + 9),
                directory.resolve("state/instances.json"), directory.resolve("logs"),
                // a probe timeout long enough for a slow, instrumented CI runner's first request (PIT's coverage run)
                Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofMillis(200),
                Map.of(
                        QWEN_8B,
                        new WorkerModel(
                                Path.of("/models/qwen3-8b.gguf"),
                                QWEN_8B_MAX_CONTEXT,
                                List.of("--jinja"),
                                List.of()
                        ),
                        QWEN_35B,
                        new WorkerModel(
                                Path.of("/models/qwen4-35b-a3b.gguf"),
                                65536,
                                List.of("--jinja"),
                                List.of("--cache")
                        )
                ));
    }
}
