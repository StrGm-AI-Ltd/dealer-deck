package com.strgmai.worker.process;

import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.FakeLlamaCpp;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.Link;
import com.strgmai.worker.config.WorkerProperties.LlamaCpp;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.ModelFile;
import com.strgmai.worker.model.ProcessExit;
import com.strgmai.worker.service.InferenceServerProcess;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The launcher starts real processes, and finds them again by their id and start time. Here, the processes are the fake
 * servers.
 */
@Tag("concurrency")
class LlamaCppLauncherTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final ModelInstanceId INSTANCE = new ModelInstanceId(
            UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")
    );

    @TempDir
    private Path directory;

    private @Nullable InferenceServerProcess started;

    @AfterEach
    void killWhatTheTestStarted() {
        if (started != null) {
            started.kill();
        }
    }

    private WorkerProperties properties(final @Nullable Path libraryPath) {
        FakeLlamaCpp.writeInto(directory);
        try {
            Files.writeString(directory.resolve("inference.key"), "the-inference-key\n");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        return new WorkerProperties(
                directory.resolve("worker.key"),
                directory.resolve("inference.key"),
                new IpAddress("127.0.0.1"),
                new Link(new IpAddress("127.0.0.1"), 1),
                new Gpu(1, 1, 1.0, List.of(directory.resolve("used")), null),
                1,
                new LlamaCpp(
                        directory.resolve("llama-server"),
                        directory.resolve("rpc-server"),
                        libraryPath,
                        List.of("env"),
                        List.of()
                ),
                new PortRange(8100, 8109),
                new PortRange(50052, 50061),
                directory.resolve("instances.json"),
                directory.resolve("logs"),
                Duration.ofMillis(50),
                Duration.ofMillis(500),
                Duration.ofSeconds(1),
                Map.of(
                        QWEN_8B,
                        new WorkerModel(
                                new ModelFile(Path.of("/models/qwen3-8b.gguf")),
                                32768,
                                List.of()
                        )
                )
        );
    }

    @Test
    void aServerRunsAsAProcessOfItsOwnWithItsLibraryPathAndALogFile() throws IOException {
        final var port = FakeLlamaCpp.freePorts(1);
        final var launcher = new LlamaCppLauncher(properties(directory.resolve("lib")));

        final var process = launcher.start(
                INSTANCE,
                new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of()),
                port
        );
        started = process;

        assertThat(process.isAlive()).isTrue();
        await()
                .atMost(WAIT)
                .ignoreExceptions()
                .untilAsserted(
                        () -> assertThat(FakeLlamaCpp.arguments(directory, "llama-server", port)).contains("-m /models/qwen3-8b.gguf -c 32768 --host 127.0.0.1 --port " + port).contains("LD_LIBRARY_PATH=" + directory.resolve("lib"))
                );
        assertThat(directory.resolve("logs/" + INSTANCE + "-main.log")).exists();
    }

    /** #198's review: a process is found again only while it runs the role's server on the instance's port. */
    @Test
    void aProcessIsFoundAgainOnlyWhileItRunsTheRolesServerOnItsPort() throws IOException {
        final var port = FakeLlamaCpp.freePorts(1);
        final var launcher = new LlamaCppLauncher(properties(null));
        final var process = launcher.start(
                INSTANCE,
                new InstanceRequest(HELPER, QWEN_8B, null, 1.0, List.of()),
                port
        );
        started = process;
        await()
                .atMost(WAIT)
                .ignoreExceptions()
                .until(() -> FakeLlamaCpp.arguments(directory, "rpc-server", port) != null);

        final var foundAgain = launcher.find(process.pid(), HELPER, port);
        assertThat(foundAgain)
                .hasValueSatisfying(found -> assertThat(found.pid()).isEqualTo(process.pid()));
        assertThat(launcher.find(process.pid(), HELPER, port + 1)).isEmpty();
        assertThat(launcher.find(process.pid(), MAIN, port)).isEmpty();
        assertThat(launcher.find(ProcessHandle.current().pid(), HELPER, port)).isEmpty();

        foundAgain.orElseThrow().stop();

        assertThat(process.onExit().join().exitCode()).isNotNull();
        assertThat(foundAgain.orElseThrow().onExit().join()).isEqualTo(new ProcessExit(null));
        assertThat(launcher.find(process.pid(), HELPER, port)).isEmpty();
        assertThat(new ProcessExit(null).failure()).isEqualTo("The inference server stopped");
    }

    /**
     * D398: llama.cpp reads its arguments from LLAMA_ARG_ variables too, so the servers never get the worker's
     * LLAMA_ARG_ variables.
     */
    /** A worker whose inference key file holds no key doesn't start (#528). */
    @Test
    void anInferenceKeyFileWithoutAKeyStopsTheWorker() throws IOException {
        final var properties = properties(null);
        Files.writeString(properties.inferenceKeyFile(), "# the inference key goes here\n");
        assertThatThrownBy(() -> new LlamaCppLauncher(properties))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessage(
                        "The inference key file " + properties.inferenceKeyFile()
                                + " holds no key, so llama-server would answer without one"
                );
    }

    /**
     * A main start checks the key file again, since llama-server reads it at each start. A key file emptied while the
     * worker runs fails the start, and nothing runs (#528). A helper doesn't read the file.
     */
    @Test
    void aMainStartAfterTheKeyFileWasEmptiedFails() throws IOException {
        final var properties = properties(null);
        final var launcher = new LlamaCppLauncher(properties);
        Files.writeString(properties.inferenceKeyFile(), "");
        final var port = FakeLlamaCpp.freePorts(1);
        final var mainRequest = new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of());
        assertThatThrownBy(() -> launcher.start(INSTANCE, mainRequest, port))
                .isInstanceOf(IOException.class)
                .hasMessage(
                        "The inference key file " + properties.inferenceKeyFile()
                                + " holds no key, so llama-server would answer without one"
                );
        assertThat(properties.logDirectory()).doesNotExist();
    }

    @Test
    void theServersNeverGetLlamaCppsArgumentVariables() {
        final var environment = new HashMap<>(
                Map.of(
                        "LLAMA_ARG_N_GPU_LAYERS",
                        "999",
                        "LLAMA_ARG_TENSOR_SPLIT",
                        "1,1",
                        "LLAMA_API_KEY",
                        "a-second-key",
                        "PATH",
                        "/usr/bin"
                )
        );

        LlamaCppLauncher.withoutLlamaArguments(environment);

        assertThat(environment).containsOnlyKeys("PATH");
    }
}
