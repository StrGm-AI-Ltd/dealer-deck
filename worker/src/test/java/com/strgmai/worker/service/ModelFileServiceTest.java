package com.strgmai.worker.service;

import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static com.strgmai.worker.api.model.ModelFileState.MISSING;
import static com.strgmai.worker.api.model.ModelFileState.PRESENT;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.worker.FakeModelFileStore;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.model.ConfiguredModelFiles;
import com.strgmai.worker.model.ModelFile;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which of the configured models' files are on the worker's disk, read again on each call. */
class ModelFileServiceTest {
    @TempDir
    private Path directory;

    private final FakeModelFileStore modelFileStore = new FakeModelFileStore();

    /** Each configured model, by name, says whether all its files are on the disk: a file put there since shows at once. */
    @Test
    void eachModelSaysWhetherAllItsFilesAreOnTheDisk() {
        final var service = new ModelFileService(
                WorkerFixtures.properties(directory),
                modelFileStore
        );
        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, MISSING),
                new ConfiguredModelFiles(QWEN_35B, MISSING)
        );

        WorkerFixtures.modelFiles(directory).forEach(modelFileStore::put);

        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, PRESENT),
                new ConfiguredModelFiles(QWEN_35B, PRESENT)
        );
    }

    /** A GGUF split into shards is there only when every shard is: the missing second shard is the one named. */
    @Test
    void aModelSplitIntoShardsNeedsEveryShard() {
        WorkerFixtures.modelFiles(directory).forEach(modelFileStore::put);
        final var secondShard = directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf");
        modelFileStore.lose(secondShard);
        final var firstShard = directory.resolve("models/qwen4-35b-a3b-00001-of-00002.gguf");
        final var service = new ModelFileService(
                WorkerFixtures.properties(directory),
                modelFileStore
        );

        assertThat(service.missingFile(new ModelFile(firstShard))).contains(secondShard);
        assertThat(service.modelFiles()).containsExactly(
                new ConfiguredModelFiles(QWEN_8B, PRESENT),
                new ConfiguredModelFiles(QWEN_35B, MISSING)
        );
    }
}
