package com.strgmai.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the configuration refuses at startup. */
class WorkerPropertiesTest {
    private static final Path MODEL_FILE = Path.of("/models/qwen3-8b.gguf");

    /** D398: llama.cpp's own memory fit places the layers; an argument that sets the placement would turn it off. */
    @Test
    void aModelsArgumentsMustntSetHowItsLayersArePlacedHoweverTheyreSpelt() {
        WorkerModel.PLACEMENT_ARGS.forEach(placementArg -> assertThatThrownBy(() -> new WorkerModel(MODEL_FILE, List.of(placementArg, "1"), List.of()))
                .as(placementArg)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(placementArg));
        List.of("--n_gpu_layers", "--tensor_split=0.4,0.6", "--n_cpu_moe", "--split-mode=row").forEach(spelling -> assertThatThrownBy(
                () -> new WorkerModel(MODEL_FILE, List.of(spelling), List.of()))
                .as(spelling)
                .isInstanceOf(IllegalArgumentException.class));
        assertThat(new WorkerModel(MODEL_FILE, List.of("--jinja", "-lm", "mmap"), List.of("--cache")).mainArgs()).containsExactly("--jinja", "-lm", "mmap");
    }

    /** A model's arguments come after the worker's, and llama.cpp takes the last value: they mustn't override them. */
    @Test
    void aModelsArgumentsMustntSetWhatTheWorkerSets() {
        WorkerModel.MAIN_ARGS_THE_WORKER_SETS.forEach(arg -> assertThatThrownBy(() -> new WorkerModel(MODEL_FILE, List.of(arg, "x"), List.of()))
                .as(arg)
                .isInstanceOf(IllegalArgumentException.class));
        WorkerModel.HELPER_ARGS_THE_WORKER_SETS.forEach(arg -> assertThatThrownBy(() -> new WorkerModel(MODEL_FILE, List.of(), List.of(arg, "x")))
                .as(arg)
                .isInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void theGpusFreeMemoryNeedsTheFilesThatSayWhatsInUse() {
        assertThatThrownBy(() -> new Gpu(1, 1, 1.0, List.of(), null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("used-memory-files");
    }

    @Test
    void aPortRangeEndsAfterItStarts() {
        assertThatThrownBy(() -> new PortRange(8200, 8100)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PortRange(8100, 8100).last()).isEqualTo(8100);
    }
}
