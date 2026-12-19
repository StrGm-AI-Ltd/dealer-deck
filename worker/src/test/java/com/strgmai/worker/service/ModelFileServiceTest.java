package com.strgmai.worker.service;

import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.model.ConfiguredModelFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which of the configured models' files are on the worker's disk, read again on each call. */
class ModelFileServiceTest {
    @TempDir
    private Path directory;

    /** Each configured model, by name, says whether all its files are on the disk: a file put there since shows at once. */
    @Test
    void eachModelSaysWhetherAllItsFilesAreOnTheDisk() {
        final var service = new ModelFileService(WorkerFixtures.properties(directory));
        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, false),
                new ConfiguredModelFiles(QWEN_35B, false)
        );

        WorkerFixtures.putModelFiles(directory);

        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, true),
                new ConfiguredModelFiles(QWEN_35B, true)
        );
    }

    /** A GGUF split into shards is there only when every shard is: the missing second shard is the one named. */
    @Test
    void aModelSplitIntoShardsNeedsEveryShard() throws IOException {
        WorkerFixtures.putModelFiles(directory);
        final var secondShard = directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf");
        Files.delete(secondShard);
        final var service = new ModelFileService(WorkerFixtures.properties(directory));

        assertThat(service.missingFile(directory.resolve("models/qwen4-35b-a3b-00001-of-00002.gguf")))
                .contains(secondShard);
        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, true),
                new ConfiguredModelFiles(QWEN_35B, false)
        );
    }

    /** A directory under the model file's name isn't its file. */
    @Test
    void aDirectoryIsntAModelsFile() throws IOException {
        final var modelFile = directory.resolve("models/qwen3-8b.gguf");
        Files.createDirectories(modelFile);

        assertThat(new ModelFileService(WorkerFixtures.properties(directory)).missingFile(modelFile)).contains(modelFile);
    }
}
