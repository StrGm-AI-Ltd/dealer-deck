package com.strgmai.worker.process;

import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.FakeLlamaCpp;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.Link;
import com.strgmai.worker.config.WorkerProperties.LlamaCpp;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.InstanceRequest;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The launcher starts real processes, here the fake servers, and finds them again by their id and start time. */
class LlamaCppLauncherTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final InstanceId INSTANCE = new InstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10"));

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
        return new WorkerProperties(directory.resolve("worker.key"), directory.resolve("inference.key"), "127.0.0.1", new Link("127.0.0.1", 1),
                new Gpu(1, 1, 1.0, List.of()), 1,
                new LlamaCpp(directory.resolve("llama-server"), directory.resolve("rpc-server"), libraryPath, List.of("env")),
                new PortRange(8100, 8109), new PortRange(50052, 50061), directory.resolve("instances.json"), directory.resolve("logs"),
                Duration.ofMillis(50), Duration.ofMillis(500), Duration.ofSeconds(1),
                Map.of(QWEN_8B, new WorkerModel(Path.of("/models/qwen3-8b.gguf"), List.of(), List.of())));
    }

    @Test
    void aServerRunsAsAProcessOfItsOwnWithItsLibraryPathAndALogFile() throws IOException {
        final var port = FakeLlamaCpp.freePorts(1);
        final var launcher = new LlamaCppLauncher(properties(directory.resolve("lib")));

        final var process = launcher.start(INSTANCE, new InstanceRequest(InstanceRole.MAIN, QWEN_8B, 32768, 1.0, List.of()), port);
        started = process;

        assertThat(process.isAlive()).isTrue();
        await().atMost(WAIT).ignoreExceptions().untilAsserted(() -> assertThat(FakeLlamaCpp.arguments(directory, "llama-server", port))
                .contains("-m /models/qwen3-8b.gguf -c 32768 --host 127.0.0.1 --port " + port)
                .contains("LD_LIBRARY_PATH=" + directory.resolve("lib")));
        assertThat(directory.resolve("logs/" + INSTANCE + "-main.log")).exists();
    }

    @Test
    void aProcessIsFoundAgainOnlyWhileItRunsAndOnlyByItsOwnStartTime() throws IOException {
        final var port = FakeLlamaCpp.freePorts(1);
        final var launcher = new LlamaCppLauncher(properties(null));
        final var process = launcher.start(INSTANCE, new InstanceRequest(InstanceRole.HELPER, QWEN_8B, null, 1.0, List.of()), port);
        started = process;
        final var startedAt = process.startedAt();

        final var foundAgain = launcher.find(process.pid(), startedAt);
        assertThat(foundAgain).hasValueSatisfying(found -> assertThat(found.pid()).isEqualTo(process.pid()));
        assertThat(launcher.find(process.pid(), Instant.parse("2000-01-01T00:00:00Z"))).isEmpty();

        foundAgain.orElseThrow().stop();

        assertThat(process.onExit().join().exitCode()).isNotNull();
        assertThat(foundAgain.orElseThrow().onExit().join()).isEqualTo(new ProcessExit(null));
        assertThat(launcher.find(process.pid(), startedAt)).isEmpty();
        assertThat(new ProcessExit(null).failure()).isEqualTo("The inference server stopped");
    }
}
