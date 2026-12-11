package com.strgmai.worker.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.worker.WorkerFixtures;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** A worker without its key doesn't start: an open worker API would let anyone run its models. */
class WorkerKeyFilterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    private Path directory;

    @Test
    void aMissingOrEmptyKeyFileStopsTheWorker() throws IOException {
        assertThatThrownBy(() -> new WorkerKeyFilter(WorkerFixtures.properties(directory), JSON))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("worker.key");

        Files.writeString(directory.resolve("worker.key"), "  \n");
        assertThatThrownBy(() -> new WorkerKeyFilter(WorkerFixtures.properties(directory), JSON))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is empty");
    }
}
