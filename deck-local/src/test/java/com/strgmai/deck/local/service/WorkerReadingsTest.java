package com.strgmai.deck.local.service;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static java.time.Instant.now;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.local.service.capacity.LocalCapacity;
import com.strgmai.deck.model.LeaseStore;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.WorkerModelName;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * A worker's real free memory, the engines it runs and its models' files, read into the server's view: placement counts
 * the last reading, and none means nothing.
 */
@ExtendWith(OutputCaptureExtension.class)
// Not a concurrency test: it never holds FakeWorkerPrograms' status replies, so the helper's latch stays open
class WorkerReadingsTest {
    private static final Worker BOARD = new Worker(
            new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")),
            new WorkerName("board-1"),
            URI.create("http://192.0.2.11:8083"),
            Path.of("/etc/deck/board-1.key"),
            gib(14),
            ACTIVE,
            Map.of(LLAMA_CPP, Path.of("/etc/deck/inference.key"))
    );
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");
    /** The small profile's model, by its upstream name, which is its workers' name for it (D403). */
    private static final WorkerModelName SMALL_MODEL = new WorkerModelName("qwen3-8b");
    private static final LocalProfileNeeds SIX_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(6));
    private static final FreeMemoryBytes EIGHT_GIB_FREE = new FreeMemoryBytes(gib(8).value());
    private static final String NO_READING_WARNING =
            "gives no reading of its free memory or its models, so DECK starts nothing there";
    private static final String READING_AGAIN =
            "gives a reading of its free memory and its models again";

    private final Object lock = new Object();
    private final LocalCapacity capacity = new LocalCapacity(
            lock,
            new LeaseStore(lock),
            gib(1),
            Duration.ofSeconds(90)
    );
    private final FakeWorkerPrograms workers = new FakeWorkerPrograms();
    private final WorkerReadings readings = new WorkerReadings(capacity, workers);

    @BeforeEach
    void findTheWorker() {
        capacity.refresh(List.of(BOARD), List.of(), capacity.lastChange(), now());
        workers.reportFreeMemory(BOARD.id(), EIGHT_GIB_FREE);
        workers.configureModel(SMALL_MODEL);
    }

    @Test
    void aReadingIsTakenIntoTheServersView() {
        final var report = readings.read(BOARD).orElseThrow();

        assertThat(report.reading().freeMemory()).isEqualTo(EIGHT_GIB_FREE);
        assertThat(report.modelFiles().holds(SMALL_MODEL)).isTrue();

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isPresent();
    }

    @Test
    void aWorkerThatGivesNoReadingGetsNothingPlacedOnIt() {
        readings.read(BOARD);
        workers.failStatus(BOARD.id());

        assertThat(readings.read(BOARD)).isEmpty();

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
    }

    @Test
    void eachMoveBetweenGivingAReadingAndNotIsLoggedOnce(final CapturedOutput output) {
        workers.failStatus(BOARD.id());
        readings.read(BOARD);
        readings.read(BOARD);
        workers.restoreStatus(BOARD.id());
        readings.read(BOARD);
        readings.read(BOARD);

        assertThat(output.getOut().split(NO_READING_WARNING, -1)).hasSize(2);
        assertThat(output.getOut().split(READING_AGAIN, -1)).hasSize(2);
    }

    /** A worker whose models can't be read gets nothing placed; its last report keeps the profile offered (D419). */
    @Test
    void aWorkerWhoseModelsCantBeReadGetsNothingPlacedButStaysAHolderForTheOffer() {
        readings.read(BOARD);
        workers.failModelsList(BOARD.id());

        assertThat(readings.read(BOARD)).isEmpty();

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isTrue();
    }

    /** A reading brings the worker's report of its models: one without the files takes no instance (D419). */
    @Test
    void aWorkerWhoseReportLacksTheModelsFilesTakesNoInstanceOfIt() {
        workers.loseModelFiles(BOARD.id());

        readings.read(BOARD);

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        assertThat(capacity.canPlace(SMALL, SMALL_MODEL, SIX_GIB)).isFalse();
        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isFalse();
    }

    /** A reading brings the engines the worker's program runs: one that reports none takes nothing (D421). */
    @Test
    void aWorkerThatReportsNoEngineTakesNothing() {
        workers.reportNoEngines(BOARD.id());

        readings.read(BOARD);

        assertThat(capacity.placementFor(SMALL, SMALL_MODEL, SIX_GIB)).isEmpty();
        assertThat(capacity.hasWorkerHoldingModelFiles(SMALL_MODEL, SIX_GIB)).isFalse();
    }
}
