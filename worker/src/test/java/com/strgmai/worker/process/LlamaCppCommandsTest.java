package com.strgmai.worker.process;

import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.process.LlamaCppArguments.LOAD_MODE_ARGS;
import static com.strgmai.worker.process.LlamaCppArguments.asLlamaCppReadsIt;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.model.HelperRef;
import com.strgmai.worker.model.InstanceRequest;
import java.nio.file.Path;
import java.util.List;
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
        assertThat(command).containsSequence("--load-mode", "mmap");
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

    /** An operator's own load mode wins, however it's spelt: the worker adds none beside it, on one worker or split. */
    @ParameterizedTest
    @ValueSource(strings = {"-lm", "--load-mode", "--load_mode"})
    void aModelThatSetsItsOwnLoadModeKeepsIt(final String loadModeArg) {
        final var properties = WorkerFixtures.properties(
                DIRECTORY,
                List.of("--jinja", loadModeArg, "mmap+mlock")
        );
        final var oneWorkerRequest = new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of());
        final var splitMainRequest = new InstanceRequest(
                MAIN,
                QWEN_35B,
                65536,
                0.55,
                List.of(new HelperRef(new InferenceServerAddress("10.0.0.2:50052"), 0.45))
        );

        List.of(oneWorkerRequest, splitMainRequest).forEach(request -> {
            final var command = LlamaCppCommands.command(properties, request, 8100);
            final var loadModeArgs = command.stream()
                    .filter(arg -> LOAD_MODE_ARGS.contains(asLlamaCppReadsIt(arg)))
                    .toList();

            assertThat(command).endsWith("--jinja", loadModeArg, "mmap+mlock");
            assertThat(loadModeArgs).containsExactly(loadModeArg);
        });
    }
}
