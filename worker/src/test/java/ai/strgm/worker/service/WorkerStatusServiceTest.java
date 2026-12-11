package ai.strgm.worker.service;

import static ai.strgm.worker.WorkerFixtures.GPU_MEMORY_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.strgm.worker.WorkerFixtures;
import ai.strgm.worker.config.WorkerProperties.PortRange;
import ai.strgm.worker.model.WorkerResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The worker's status: its configured figures, and its GPU's free memory now. */
class WorkerStatusServiceTest {
    @TempDir
    private Path directory;

    private WorkerStatusService serviceReading(final List<Path> usedMemoryFiles) {
        return new WorkerStatusService(WorkerFixtures.properties(directory, new PortRange(8100, 8109), Duration.ofMillis(20), Duration.ofMillis(200),
                usedMemoryFiles));
    }

    @Test
    void theFreeMemoryIsTheMemoryLessWhatTheFilesSayIsInUse() throws IOException {
        final var vramUsed = Files.writeString(directory.resolve("mem_info_vram_used"), "536870912\n");
        final var gttUsed = Files.writeString(directory.resolve("mem_info_gtt_used"), "1073741824");

        assertThat(serviceReading(List.of(vramUsed, gttUsed)).resources()).isEqualTo(new WorkerResources(GPU_MEMORY_BYTES,
                GPU_MEMORY_BYTES - 536_870_912L - 1_073_741_824L, 448_000_000_000L, 14.0, "10.0.0.1", 662_500_000L, 1_500_000_000L));
    }

    @Test
    void theFreeMemoryIsNeverBelowNothingAndIsAllOfItWithoutFiles() throws IOException {
        final var overcommitted = Files.writeString(directory.resolve("mem_info_gtt_used"), String.valueOf(GPU_MEMORY_BYTES + 1));

        assertThat(serviceReading(List.of(overcommitted)).resources().freeMemoryBytes()).isZero();
        assertThat(serviceReading(List.of()).resources().freeMemoryBytes()).isEqualTo(GPU_MEMORY_BYTES);
    }

    @Test
    void aFileThatCantBeReadFailsWithItsPath() {
        final var missing = directory.resolve("mem_info_vram_used");

        assertThatThrownBy(() -> serviceReading(List.of(missing)).resources())
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("mem_info_vram_used");
    }
}
