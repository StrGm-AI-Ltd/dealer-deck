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
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** A worker's real free memory, read into the server's view: placement counts the last reading, and none means nothing. */
@ExtendWith(OutputCaptureExtension.class)
class FreeMemoryReadingsTest {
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
    private static final LocalProfileNeeds SIX_GIB = new LocalProfileNeeds(LLAMA_CPP, gib(6));
    private static final FreeMemoryBytes EIGHT_GIB_FREE = new FreeMemoryBytes(gib(8).value());
    private static final String NO_READING_WARNING = "gives no reading of its free memory, so DECK starts nothing there";
    private static final String READING_AGAIN = "gives a reading of its free memory again";

    private final Object lock = new Object();
    private final LocalCapacity capacity = new LocalCapacity(lock, new LeaseStore(lock), gib(1));
    private final FakeWorkerPrograms workers = new FakeWorkerPrograms();
    private final FreeMemoryReadings readings = new FreeMemoryReadings(capacity, workers);

    @BeforeEach
    void findTheWorker() {
        capacity.refresh(List.of(BOARD), List.of(), capacity.lastChange(), now());
        workers.reportFreeMemory(BOARD.id(), EIGHT_GIB_FREE);
    }

    @Test
    void aReadingIsTakenIntoTheServersView() {
        assertThat(readings.read(BOARD)).contains(EIGHT_GIB_FREE);

        assertThat(capacity.placementFor(SMALL, SIX_GIB)).isPresent();
    }

    @Test
    void aWorkerThatGivesNoReadingGetsNothingPlacedOnIt() {
        readings.read(BOARD);
        workers.failStatus(BOARD.id());

        assertThat(readings.read(BOARD)).isEmpty();

        assertThat(capacity.placementFor(SMALL, SIX_GIB)).isEmpty();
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
}
