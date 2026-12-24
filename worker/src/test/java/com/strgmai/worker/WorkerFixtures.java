package com.strgmai.worker;

import com.strgmai.types.IpAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.Link;
import com.strgmai.worker.config.WorkerProperties.LlamaCpp;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.ModelFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A worker's configuration for the tests: two models, ports from 8100 and from 50052, and its files under
 * {@code directory}. Qwen4's files are a GGUF split into two shards. {@link #putModelFiles} puts the models' files
 * there.
 */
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
    /** Every model's main arguments, unless a test sets its own. */
    private static final List<String> MAIN_ARGS = List.of("--jinja");

    private WorkerFixtures() {}

    /**
     * The models' files under {@code directory}, where {@link #properties} says they are. Qwen4's files are its two
     * shards.
     */
    public static List<Path> modelFiles(final Path directory) {
        return List.of(
                directory.resolve("models/qwen3-8b.gguf"),
                directory.resolve("models/qwen4-35b-a3b-00001-of-00002.gguf"),
                directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf")
        );
    }

    /** Puts the models' files on the disk, where {@link #properties} says they are, under {@code directory}. */
    public static void putModelFiles(final Path directory) {
        try {
            Files.createDirectories(directory.resolve("models"));
            for (final var modelFile : modelFiles(directory)) {
                Files.writeString(modelFile, "GGUF");
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    public static WorkerProperties properties(final Path directory) {
        return properties(directory, MAIN_ARGS);
    }

    /** The fixture's properties, with {@code mainArgs} for every model. */
    public static WorkerProperties properties(final Path directory, final List<String> mainArgs) {
        return properties(
                directory,
                new PortRange(FIRST_MAIN_PORT, FIRST_MAIN_PORT + 9),
                List.of(directory.resolve("mem_info_gtt_used")),
                null,
                mainArgs
        );
    }

    public static WorkerProperties properties(
            final Path directory,
            final PortRange mainPorts,
            final List<Path> usedMemoryFiles,
            final @Nullable Path memInfoFile
    ) {
        return properties(directory, mainPorts, usedMemoryFiles, memInfoFile, MAIN_ARGS);
    }

    private static WorkerProperties properties(
            final Path directory,
            final PortRange mainPorts,
            final List<Path> usedMemoryFiles,
            final @Nullable Path memInfoFile,
            final List<String> mainArgs
    ) {
        return new WorkerProperties(directory.resolve("worker.key"), directory.resolve("inference.key"), HOST,
                new Link(LINK_ADDRESS, 662_500_000L),
                new Gpu(GPU_MEMORY_BYTES, 448_000_000_000L, 14.0, usedMemoryFiles, memInfoFile),
                1_500_000_000L,
                new LlamaCpp(
                        Path.of("/opt/llama/llama-server"),
                        Path.of("/opt/llama/rpc-server"),
                        Path.of("/opt/llama"),
                        List.of("setsid"),
                        List.of("--cache")
                ),
                mainPorts, new PortRange(FIRST_HELPER_PORT, FIRST_HELPER_PORT + 9),
                directory.resolve("state/instances.json"), directory.resolve("logs"),
                // a probe timeout long enough for a slow, instrumented CI runner's first request (PIT's coverage run)
                Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofMillis(200),
                Map.of(
                        QWEN_8B,
                        new WorkerModel(
                                new ModelFile(directory.resolve("models/qwen3-8b.gguf")),
                                QWEN_8B_MAX_CONTEXT,
                                mainArgs
                        ),
                        QWEN_35B,
                        new WorkerModel(
                                new ModelFile(
                                        directory.resolve("models/qwen4-35b-a3b-00001-of-00002.gguf")
                                ),
                                65536,
                                mainArgs
                        )
                ));
    }
}
