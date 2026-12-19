package com.strgmai.worker.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** A model's files from the file its configuration names, as llama.cpp's gguf-split names a model's shards. */
class ModelFileNamesTest {
    /** A first shard names every shard of the model. */
    @Test
    void aFirstShardNamesEveryShard() {
        final var firstShard = Path.of("/models/m-00001-of-00003.gguf");

        assertThat(ModelFileNames.filesOf(firstShard)).containsExactly(
                Path.of("/models/m-00001-of-00003.gguf"),
                Path.of("/models/m-00002-of-00003.gguf"),
                Path.of("/models/m-00003-of-00003.gguf")
        );
    }

    /** A file that isn't a shard, or only looks like one, stands for itself. */
    @Test
    void aFileThatIsntAShardStandsForItself() {
        assertThat(ModelFileNames.filesOf(Path.of("/models/qwen3-8b.gguf")))
                .containsExactly(Path.of("/models/qwen3-8b.gguf"));
        assertThat(ModelFileNames.filesOf(Path.of("/models/m-1-of-2.gguf")))
                .containsExactly(Path.of("/models/m-1-of-2.gguf"));
    }

    /** Any shard but the first, a count of none, or a number above the count can't name a model llama.cpp could load. */
    @Test
    void onlyAFirstShardOfAtLeastOneNamesAModel() {
        assertThatThrownBy(() -> ModelFileNames.filesOf(Path.of("/models/m-00002-of-00003.gguf")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelFileNames.filesOf(Path.of("/models/m-00001-of-00000.gguf")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelFileNames.filesOf(Path.of("/models/m-00003-of-00002.gguf")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
