package com.strgmai.worker.process;

import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.HelperRef;
import com.strgmai.worker.model.InstanceRequest;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * llama.cpp's commands. They never split the layers (D398), and they map a main instance's model file (D428). The RPC
 * server listens only on the link between the workers.
 */
class LlamaCppCommandsTest {
    private static final Path DIRECTORY = Path.of("/var/lib/deck-worker");
    private static final List<String> PLACEMENT_ARGS = List.of(
            "-ngl",
            "--n-gpu-layers",
            "-ts",
            "--tensor-split",
            "--fit"
    );
    private static final List<String> LOAD_MODE_ARGS = List.of("-lm", "--load-mode");

    @Test
    void aModelOnOneWorkerIsALlamaServerWithItsContextTheInferenceKeyAndItsFileMapped() {
        final var request = new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of());

        assertThat(LlamaCppCommands.command(WorkerFixtures.properties(DIRECTORY), request, 8100))
                .containsExactly(
                        "setsid",
                        "/opt/llama/llama-server",
                        "-m",
                        "/var/lib/deck-worker/models/qwen3-8b.gguf",
                        "-c",
                        "32768",
                        "--host",
                        "192.0.2.11",
                        "--port",
                        "8100",
                        "--api-key-file",
                        "/var/lib/deck-worker/inference.key",
                        "--load-mode",
                        "mmap",
                        "--jinja"
                );
    }

    @Test
    void aSplitModelsMainPartMapsItsFileAndNamesItsHelpersButNeverTheShares() {
        final var request = new InstanceRequest(MAIN, QWEN_35B, 65536, 0.55,
                List.of(new HelperRef(new InferenceServerAddress("10.0.0.2:50052"), 0.25), new HelperRef(new InferenceServerAddress("10.0.0.3:50052"), 0.2)));

        final var command = LlamaCppCommands.command(
                WorkerFixtures.properties(DIRECTORY),
                request,
                8101
        );

        assertThat(command).containsSubsequence("--rpc", "10.0.0.2:50052,10.0.0.3:50052");
        assertThat(command).containsSubsequence("--load-mode", "mmap");
        assertThat(command).doesNotContainAnyElementsOf(PLACEMENT_ARGS);
        assertThat(String.join(" ", command)).doesNotContain("0.55").doesNotContain("0.25");
    }

    @Test
    void aHelperIsAnRpcServerOnTheLink() {
        final var request = new InstanceRequest(HELPER, QWEN_35B, null, 0.45, List.of());

        assertThat(LlamaCppCommands.command(WorkerFixtures.properties(DIRECTORY), request, 50052))
                .containsExactly("setsid", "/opt/llama/rpc-server", "--host", "10.0.0.1", "--port", "50052", "--cache");
    }

    /**
     * D421: a helper takes llama.cpp's helper arguments whatever the model, even a model that the configuration doesn't
     * name.
     */
    @Test
    void aHelperIsTheSameProgramWhateverTheModel() {
        final var properties = WorkerFixtures.properties(DIRECTORY);
        final var helperForAConfiguredModel = new InstanceRequest(HELPER, QWEN_35B, null, 0.45, List.of());
        final var helperForAnotherModel = new InstanceRequest(
                HELPER,
                new WorkerModelName("qwen5"),
                null,
                0.45,
                List.of()
        );

        assertThat(LlamaCppCommands.command(properties, helperForAnotherModel, 50052))
                .isEqualTo(LlamaCppCommands.command(properties, helperForAConfiguredModel, 50052));
    }

    /** An operator's own load mode wins: the worker adds none beside it, on one worker or split. */
    @ParameterizedTest
    @ValueSource(strings = {"-lm", "--load-mode"})
    void aModelThatSetsItsOwnLoadModeKeepsIt(final String loadModeArg) {
        final var properties = withMainArgs(List.of("--jinja", loadModeArg, "mmap+mlock"));
        final var oneWorker = new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of());
        final var split = new InstanceRequest(
                MAIN,
                QWEN_35B,
                65536,
                0.55,
                List.of(new HelperRef(new InferenceServerAddress("10.0.0.2:50052"), 0.45))
        );

        List.of(oneWorker, split).forEach(request -> {
            final var command = LlamaCppCommands.command(properties, request, 8100);

            assertThat(command).endsWith("--jinja", loadModeArg, "mmap+mlock");
            assertThat(command.stream().filter(LOAD_MODE_ARGS::contains))
                    .containsExactly(loadModeArg);
        });
    }

    /** The fixture's properties, with {@code mainArgs} for every model. */
    private static WorkerProperties withMainArgs(final List<String> mainArgs) {
        final var properties = WorkerFixtures.properties(DIRECTORY);
        final Map<WorkerModelName, WorkerModel> models = properties.models().entrySet().stream()
                .collect(toMap(
                        Map.Entry::getKey,
                        entry -> new WorkerModel(
                                entry.getValue().file(),
                                entry.getValue().maxContextWindow(),
                                mainArgs
                        )
                ));
        return new WorkerProperties(
                properties.keyFile(),
                properties.inferenceKeyFile(),
                properties.host(),
                properties.link(),
                properties.gpu(),
                properties.storageReadBytesPerSecond(),
                properties.llamaCpp(),
                properties.mainPorts(),
                properties.helperPorts(),
                properties.stateFile(),
                properties.logDirectory(),
                properties.readinessInterval(),
                properties.probeTimeout(),
                properties.stopGrace(),
                models
        );
    }
}
