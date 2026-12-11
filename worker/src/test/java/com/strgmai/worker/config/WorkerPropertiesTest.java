package com.strgmai.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    void aModelsArgumentsMustntSetHowItsLayersArePlaced() {
        WorkerModel.PLACEMENT_ARGS.forEach(placementArg -> assertThatThrownBy(() -> new WorkerModel(MODEL_FILE, List.of(placementArg, "1"), List.of()))
                .as(placementArg)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(placementArg));
        assertThat(new WorkerModel(MODEL_FILE, List.of("--jinja", "-fa", "on"), List.of("--cache")).mainArgs()).containsExactly("--jinja", "-fa", "on");
    }

    @Test
    void aPortRangeEndsAfterItStarts() {
        assertThatThrownBy(() -> new PortRange(8200, 8100)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PortRange(8100, 8100).last()).isEqualTo(8100);
    }
}
