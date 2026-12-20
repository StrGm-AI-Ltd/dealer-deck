package com.strgmai.worker.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The model files on the worker's own disk. */
class DiskModelFileStoreTest {
    @TempDir
    private Path directory;

    private final DiskModelFileStore modelFileStore = new DiskModelFileStore();

    /** A file on the disk is held, from the moment it's put there; one that isn't, or a directory under its name, isn't. */
    @Test
    void aFileOnTheDiskIsHeldAndADirectoryIsnt() throws IOException {
        final var modelFile = directory.resolve("qwen3-8b.gguf");
        assertThat(modelFileStore.holds(modelFile)).isFalse();

        Files.writeString(modelFile, "GGUF");

        assertThat(modelFileStore.holds(modelFile)).isTrue();
        final var directoryUnderAModelFilesName = Files.createDirectories(
                directory.resolve("qwen4-35b-a3b.gguf")
        );
        assertThat(modelFileStore.holds(directoryUnderAModelFilesName)).isFalse();
    }

    /** A file the worker can't read, which llama-server couldn't load, isn't held. */
    @Test
    void aFileTheWorkerCantReadIsntHeld() throws IOException {
        final var modelFile = Files.writeString(directory.resolve("qwen3-8b.gguf"), "GGUF");
        Files.setPosixFilePermissions(modelFile, Set.of());

        assertThat(modelFileStore.holds(modelFile)).isFalse();
    }
}
