package com.strgmai.worker.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * A model's file as a worker's configuration names it, and its files. The files follow the names that llama.cpp's
 * gguf-split gives a model's shards.
 */
class ModelFileTest {
    /** A first shard names every shard of the model. */
    @Test
    void aFirstShardNamesEveryShard() {
        final var firstShard = new ModelFile(Path.of("/models/m-00001-of-00003.gguf"));

        assertThat(firstShard.files()).containsExactly(
                Path.of("/models/m-00001-of-00003.gguf"),
                Path.of("/models/m-00002-of-00003.gguf"),
                Path.of("/models/m-00003-of-00003.gguf")
        );
    }

    /** A file that isn't a shard, or only looks like one, stands for itself. */
    @Test
    void aFileThatIsntAShardStandsForItself() {
        assertThat(new ModelFile(Path.of("/models/qwen3-8b.gguf")).files())
                .containsExactly(Path.of("/models/qwen3-8b.gguf"));
        assertThat(new ModelFile(Path.of("/models/m-1-of-2.gguf")).files())
                .containsExactly(Path.of("/models/m-1-of-2.gguf"));
    }

    /**
     * Any shard but the first, a count of none, or a number above the count can't name a model that llama.cpp could
     * load. Creating such a model file throws, so a worker configured with such a file doesn't start.
     */
    @Test
    void onlyAFirstShardOfAtLeastOneNamesAModel() {
        assertThatThrownBy(() -> new ModelFile(Path.of("/models/m-00002-of-00003.gguf")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model split into shards is named by its first shard, "
                        + "which llama.cpp loads it from, not by /models/m-00002-of-00003.gguf");
        assertThatThrownBy(() -> new ModelFile(Path.of("/models/m-00001-of-00000.gguf")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ModelFile(Path.of("/models/m-00003-of-00002.gguf")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Spring binds a configured file from its text, through valueOf. */
    @Test
    void aConfiguredFileBindsFromItsText() {
        assertThat(ModelFile.valueOf("/models/qwen3-8b.gguf"))
                .isEqualTo(new ModelFile(Path.of("/models/qwen3-8b.gguf")));
    }
}
