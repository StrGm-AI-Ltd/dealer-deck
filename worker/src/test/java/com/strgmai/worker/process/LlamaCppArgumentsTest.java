package com.strgmai.worker.process;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.LlamaCpp;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.ModelFile;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** llama.cpp's rules for a model's arguments and the helpers', checked when the worker starts. */
class LlamaCppArgumentsTest {
    private static final WorkerModelName QWEN = new WorkerModelName("qwen3-8b");
    private static final Path MODEL_FILE = Path.of("/models/qwen3-8b.gguf");

    @TempDir
    private Path directory;

    private static void assertRefused(final WorkerModel workerModel) {
        assertThatThrownBy(() -> LlamaCppArguments.check(Map.of(QWEN, workerModel), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Model qwen3-8b's arguments ");
    }

    /** D398: llama.cpp's own memory fit places the layers; an argument that sets the placement would turn it off. */
    @Test
    void aModelsArgumentsMustntSetHowItsLayersArePlacedHoweverTheyreSpelt() {
        LlamaCppArguments.PLACEMENT_ARGS.forEach(
                placementArg -> assertRefused(model(List.of(placementArg, "1")))
        );
        List.of("--n_gpu_layers", "--tensor_split=0.4,0.6", "--n_cpu_moe", "--split-mode=row")
                .forEach(spelling -> assertRefused(model(List.of(spelling))));
        assertThatCode(
                () -> LlamaCppArguments.check(
                        Map.of(QWEN, model(List.of("--jinja", "-lm", "mmap"))),
                        List.of("--cache")
                )
        )
                .doesNotThrowAnyException();
    }

    /**
     * A model's arguments come after the worker's arguments, and llama.cpp takes the last value. So a model's arguments
     * mustn't override the worker's arguments.
     */
    @Test
    void aModelsArgumentsMustntSetWhatTheWorkerSets() {
        LlamaCppArguments.MAIN_ARGS_THE_WORKER_SETS.forEach(
                arg -> assertRefused(model(List.of(arg, "x")))
        );
    }

    /**
     * D421: the helpers' arguments are llama.cpp's arguments, not a model's. They mustn't override what the worker
     * sets.
     */
    @Test
    void theHelpersArgumentsMustntSetWhatTheWorkerSets() {
        LlamaCppArguments.HELPER_ARGS_THE_WORKER_SETS.forEach(
                arg -> assertThatThrownBy(
                        () -> LlamaCppArguments.check(
                                Map.of(QWEN, model(List.of())),
                                List.of(arg, "x")
                        )
                )
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageStartingWith("The helpers' arguments mustn't set what the worker sets itself: ")
        );
    }

    /** A model that breaks llama.cpp's rules stops the worker at startup, when the launcher is made. */
    @Test
    void aModelThatBreaksTheRulesStopsTheWorker() {
        final var properties = WorkerFixtures.properties(directory);
        final var withAPlacement = new WorkerProperties(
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
                Map.of(QWEN, model(List.of("-ngl", "999")))
        );

        assertThatThrownBy(() -> new LlamaCppLauncher(withAPlacement))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("-ngl");
    }

    /**
     * Helper arguments that break llama.cpp's rules stop the worker at startup too, when the launcher is made (D421).
     */
    @Test
    void helperArgumentsThatBreakTheRulesStopTheWorker() {
        final var properties = WorkerFixtures.properties(directory);
        final var llamaCpp = properties.llamaCpp();
        final var withAHelperHost = new WorkerProperties(
                properties.keyFile(),
                properties.inferenceKeyFile(),
                properties.host(),
                properties.link(),
                properties.gpu(),
                properties.storageReadBytesPerSecond(),
                new LlamaCpp(
                        llamaCpp.llamaServer(),
                        llamaCpp.rpcServer(),
                        llamaCpp.libraryPath(),
                        llamaCpp.launchPrefix(),
                        List.of("--host", "0.0.0.0")
                ),
                properties.mainPorts(),
                properties.helperPorts(),
                properties.stateFile(),
                properties.logDirectory(),
                properties.readinessInterval(),
                properties.probeTimeout(),
                properties.stopGrace(),
                properties.models()
        );

        assertThatThrownBy(() -> new LlamaCppLauncher(withAHelperHost))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The helpers' arguments mustn't set what the worker sets itself: [--host]");
    }

    /** Qwen3-8B's file, with {@code mainArgs}. */
    private static WorkerModel model(final List<String> mainArgs) {
        return new WorkerModel(new ModelFile(MODEL_FILE), 32768, mainArgs);
    }
}
