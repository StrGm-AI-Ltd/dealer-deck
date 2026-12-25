package com.strgmai.worker.service;

import static com.strgmai.worker.WorkerFixtures.GPU_MEMORY_BYTES;
import static com.strgmai.worker.api.model.InferenceEngine.LLAMA_CPP;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.api.model.LinkState;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.model.WorkerResources;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The worker's status: its configured figures, its GPU's free memory now, and whether its link is up. The free memory
 * is no more than the system has available.
 */
@ExtendWith(OutputCaptureExtension.class)
class WorkerStatusServiceTest {
    private static final long GIB = 1L << 30;

    @TempDir
    private Path directory;

    /** What the host's interfaces say of the link's address. */
    private final AtomicReference<LinkState> linkState = new AtomicReference<>(UP);

    private WorkerStatusService serviceReading(
            final List<Path> usedMemoryFiles,
            final @Nullable Path memInfoFile
    ) {
        return new WorkerStatusService(
                WorkerFixtures.properties(
                        directory,
                        new PortRange(8100, 8109),
                        usedMemoryFiles,
                        memInfoFile
                ),
                linkAddress -> linkState.get()
        );
    }

    private Path memInfo(final long availableKibibytes) throws IOException {
        return Files.writeString(directory.resolve("meminfo"),
                "MemTotal:       16000000 kB\nMemFree:         1000000 kB\nMemAvailable:   " + availableKibibytes + " kB\n");
    }

    @Test
    void theFreeMemoryIsTheMemoryLessWhatTheFilesSayIsInUse() throws IOException {
        final var vramUsed = Files.writeString(
                directory.resolve("mem_info_vram_used"),
                "536870912\n"
        );
        final var gttUsed = Files.writeString(directory.resolve("mem_info_gtt_used"), "1073741824");

        final var service = serviceReading(List.of(vramUsed, gttUsed), null);
        final var properties = WorkerFixtures.properties(directory);

        assertThat(service.resources())
                .isEqualTo(
                        new WorkerResources(
                                GPU_MEMORY_BYTES,
                                GPU_MEMORY_BYTES - 536_870_912L - 1_073_741_824L,
                                448_000_000_000L,
                                14.0,
                                new IpAddress("10.0.0.1"),
                                662_500_000L,
                                UP,
                                1_500_000_000L,
                                Set.of(LLAMA_CPP),
                                ConfigurationRevisions.revisionOf(
                                        properties.models(),
                                        properties.llamaCpp().helperArgs()
                                )
                        )
                );
    }

    /**
     * D429: the link is down while its address is on no interface that is up. Each reading asks again, and only a
     * change is logged.
     */
    @Test
    void eachReadingSaysWhetherTheLinkIsUpAndLogsAChange(
            final CapturedOutput output
    ) throws IOException {
        final var gttUsed = Files.writeString(directory.resolve("mem_info_gtt_used"), "0");
        final var service = serviceReading(List.of(gttUsed), null);
        assertThat(output).contains("Link address 10.0.0.1 is up");

        linkState.set(DOWN);
        assertThat(service.resources().linkState()).isEqualTo(DOWN);
        assertThat(service.resources().linkState()).isEqualTo(DOWN);
        linkState.set(UP);
        assertThat(service.resources().linkState()).isEqualTo(UP);

        final var downLine = "Link address 10.0.0.1 is now down, after up";
        assertThat(output.getOut()).containsOnlyOnce(downLine);
        assertThat(logLineWith(output, downLine)).contains("WARN");
        assertThat(logLineWith(output, "Link address 10.0.0.1 is now up, after down"))
                .contains("INFO");
    }

    /** D429: a link that is down when the worker starts is a warning: the worker then takes no part in a split. */
    @Test
    void aLinkThatIsDownWhenTheWorkerStartsIsAWarning(
            final CapturedOutput output
    ) throws IOException {
        final var gttUsed = Files.writeString(directory.resolve("mem_info_gtt_used"), "0");
        linkState.set(DOWN);

        serviceReading(List.of(gttUsed), null);

        assertThat(logLineWith(output, "Link address 10.0.0.1 is down")).contains("WARN");
    }

    /** The first line of {@code output} that holds {@code text}. */
    private static String logLineWith(final CapturedOutput output, final String text) {
        return output.getOut().lines()
                .filter(line -> line.contains(text))
                .findFirst()
                .orElseThrow();
    }

    /**
     * On unified memory, the GPU's counters don't include what the system uses. So what the system has available caps
     * the free memory.
     */
    @Test
    void theFreeMemoryIsNoMoreThanTheSystemHasAvailable() throws IOException {
        final var gttUsed = Files.writeString(
                directory.resolve("mem_info_gtt_used"),
                String.valueOf(GIB)
        );

        assertThat(
                serviceReading(List.of(gttUsed), memInfo(2 * 1024 * 1024))
                        .resources()
                        .freeMemoryBytes()
        )
                .isEqualTo(2 * GIB);
        assertThat(
                serviceReading(List.of(gttUsed), memInfo(64L * 1024 * 1024))
                        .resources()
                        .freeMemoryBytes()
        )
                .isEqualTo(GPU_MEMORY_BYTES - GIB);
    }

    @Test
    void theFreeMemoryIsNeverBelowNothing() throws IOException {
        final var overcommitted = Files.writeString(
                directory.resolve("mem_info_gtt_used"),
                String.valueOf(GPU_MEMORY_BYTES + 1)
        );

        assertThat(serviceReading(List.of(overcommitted), null).resources().freeMemoryBytes())
                .isZero();
    }

    @Test
    void aFileThatCantBeReadFailsWithItsPath() throws IOException {
        final var gttUsed = Files.writeString(directory.resolve("mem_info_gtt_used"), "0");
        assertThatThrownBy(
                () -> serviceReading(List.of(directory.resolve("mem_info_vram_used")), null).resources()
        )
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("mem_info_vram_used");
        assertThatThrownBy(
                () -> serviceReading(List.of(gttUsed), directory.resolve("no-meminfo")).resources()
        )
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("no-meminfo");
        final var withoutAvailable = Files.writeString(
                directory.resolve("meminfo"),
                "MemTotal: 16000000 kB\n"
        );
        assertThatThrownBy(() -> serviceReading(List.of(gttUsed), withoutAvailable).resources())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MemAvailable");
    }
}
