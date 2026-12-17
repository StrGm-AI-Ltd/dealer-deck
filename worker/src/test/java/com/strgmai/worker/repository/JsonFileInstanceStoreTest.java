package com.strgmai.worker.repository;

import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.RUNNING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.model.HelperRef;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.StoredInstance;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** The worker's instances, kept in a file between runs. */
class InstanceStoreTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final StoredInstance SPLIT_MAIN = new StoredInstance(
            new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")),
            new InstanceRequest(
                    MAIN,
                    QWEN_35B,
                    65536,
                    0.55,
                    List.of(new HelperRef(new InferenceServerAddress("10.0.0.2:50052"), 0.45))
            ),
            8100,
            4242L,
            RUNNING,
            null,
            Instant.parse("2026-12-11T06:00:00Z")
    );
    private static final StoredInstance FAILED_HELPER = new StoredInstance(
            new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d11")),
            new InstanceRequest(HELPER, QWEN_35B, null, 0.45, List.of()),
            50052,
            null,
            FAILED,
            "The inference server stopped with exit code 137",
            Instant.parse("2026-12-11T06:01:00Z")
    );

    @TempDir
    private Path directory;

    private JsonFileInstanceStore store() {
        return new JsonFileInstanceStore(WorkerFixtures.properties(directory), JSON);
    }

    @Test
    void theFirstRunHasNoInstances() {
        assertThat(store().load()).isEmpty();
    }

    @Test
    void theInstancesReadBackAsTheyWereSaved() {
        store().save(List.of(SPLIT_MAIN, FAILED_HELPER));

        assertThat(store().load()).containsExactly(SPLIT_MAIN, FAILED_HELPER);
        assertThat(directory.resolve("state"))
                .isDirectoryContaining(
                        path -> path.getFileName().toString().equals("instances.json")
                );
    }

    @Test
    void aSaveReplacesTheWholeFileAndLeavesNothingBehind() throws IOException {
        store().save(List.of(SPLIT_MAIN, FAILED_HELPER));
        store().save(List.of(FAILED_HELPER));

        assertThat(store().load()).containsExactly(FAILED_HELPER);
        try (var files = Files.list(directory.resolve("state"))) {
            assertThat(files).hasSize(1);
        }
    }

    @Test
    void aFileThatCantBeReadOrWrittenStopsTheWorkerWithItsPath() throws IOException {
        Files.createDirectories(directory.resolve("state"));
        Files.writeString(directory.resolve("state/instances.json"), "not json");
        assertThatThrownBy(() -> store().load())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("instances.json");
        Files.delete(directory.resolve("state/instances.json"));
        Files.createDirectories(directory.resolve("state/instances.json"));
        assertThatThrownBy(() -> store().load())
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("instances.json");

        Files.writeString(directory.resolve("blocked"), "a file where a directory should be");
        final var blocked = new JsonFileInstanceStore(
                WorkerFixtures.properties(directory.resolve("blocked")),
                JSON
        );
        assertThatThrownBy(() -> blocked.save(List.of()))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("instances.json");
    }
}
