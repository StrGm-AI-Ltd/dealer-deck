package com.strgmai.deck.model;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.LifecycleState.DISABLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A worker: which instances it takes and could hold, and its name and id. */
class WorkerTest {
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final Map<Engine, Path> LLAMA_CPP_KEY = Map.of(
            LLAMA_CPP,
            Path.of("/etc/deck/llama-cpp.key")
    );

    @Test
    void onlyAnActiveWorkerAuthorizedForTheEngineMayRunIt() {
        assertThat(worker(ACTIVE, LLAMA_CPP_KEY).mayRun(LLAMA_CPP)).isTrue();
        assertThat(worker(DISABLED, LLAMA_CPP_KEY).mayRun(LLAMA_CPP)).isFalse();
        assertThat(worker(ACTIVE, Map.of()).mayRun(LLAMA_CPP)).isFalse();
    }

    @Test
    void aWorkerCouldHoldAnInstanceOfAnEngineItRunsThatFitsItsMemory() {
        final var oneGibibyte = new LocalProfileNeeds(LLAMA_CPP, gib(1));
        final var twoGibibytes = new LocalProfileNeeds(LLAMA_CPP, gib(2));

        assertThat(worker(ACTIVE, LLAMA_CPP_KEY).couldHold(oneGibibyte)).isTrue();
        assertThat(worker(ACTIVE, LLAMA_CPP_KEY).couldHold(twoGibibytes)).isFalse();
        assertThat(worker(ACTIVE, Map.of()).couldHold(oneGibibyte)).isFalse();
        assertThat(worker(DISABLED, LLAMA_CPP_KEY).couldHold(oneGibibyte)).isFalse();
    }

    @Test
    void aWorkersNameIsntBlankAndItsIdsReadAsTheirValues() {
        assertThatThrownBy(() -> new WorkerName(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new WorkerName("board-1")).hasToString("board-1");
        assertThat(BOARD_1).hasToString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1");
    }

    private static Worker worker(
            final LifecycleState state,
            final Map<Engine, Path> inferenceKeyFiles
    ) {
        return new Worker(
                BOARD_1,
                new WorkerName("board-1"),
                URI.create("http://192.0.2.11:8083"),
                Path.of("/etc/deck/board-1.key"),
                gib(1),
                state,
                inferenceKeyFiles
        );
    }
}
