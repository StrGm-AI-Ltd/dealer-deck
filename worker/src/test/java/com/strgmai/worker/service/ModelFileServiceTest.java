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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Which of the configured models' files are on the worker's disk, read again on each call. */
@ExtendWith(OutputCaptureExtension.class)
class ModelFileServiceTest {
    @TempDir
    private Path directory;

    private final FakeModelFileStore modelFileStore = new FakeModelFileStore();

    /**
     * Each configured model, by name, says whether all its files are on the disk. A file put there since the last call
     * shows at once.
     */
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

    /**
     * At its start, the worker warns of each configured model whose files aren't all on the disk. The warning names the
     * missing file.
     */
    @Test
    void theWorkerWarnsAtItsStartOfEachModelMissingAFile(final CapturedOutput output) {
        WorkerFixtures.modelFiles(directory).forEach(modelFileStore::put);
        new ModelFileService(WorkerFixtures.properties(directory), modelFileStore);
        assertThat(output.getOut()).doesNotContain("files aren't all on this worker");

        modelFileStore.lose(directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf"));
        new ModelFileService(WorkerFixtures.properties(directory), modelFileStore);

        assertThat(output.getOut())
                .contains("WARN")
                .contains("Model qwen4-35b-a3b's files aren't all on this worker, "
                        + "so it can't run a main instance of it: %s is missing"
                        .formatted(directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf")));
    }

    /**
     * A GGUF split into shards is there only when every shard is there. The missing second shard is the file that's
     * named.
     */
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
