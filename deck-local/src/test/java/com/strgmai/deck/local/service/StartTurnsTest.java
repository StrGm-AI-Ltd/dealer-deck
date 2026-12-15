package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.model.WorkerId;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** One start at a time on each worker, in the order they asked (D411). */
class StartTurnsTest {
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    /** Long enough for a start that isn't waiting to have taken its turn. */
    private static final Duration A_MOMENT = Duration.ofMillis(200);

    private final StartTurns startTurns = new StartTurns();

    @Test
    void aSecondStartOnAWorkerWaitsUntilTheFirstGivesItsTurnBack() throws InterruptedException {
        final var firstTurn = startTurns.awaitTurn(BOARD_1);
        final var secondHasItsTurn = new AtomicBoolean();
        final var second = Thread.ofVirtual().start(() -> {
            try (var secondTurn = startTurns.awaitTurn(BOARD_1)) {
                secondHasItsTurn.set(true);
            }
        });

        Thread.sleep(A_MOMENT);
        assertThat(secondHasItsTurn).isFalse();
        firstTurn.close();
        await().untilTrue(secondHasItsTurn);
        second.join();
    }

    @Test
    void anotherWorkersStartDoesntWait() {
        try (var boardOneTurn = startTurns.awaitTurn(BOARD_1); var boardTwoTurn = startTurns.awaitTurn(BOARD_2)) {
            assertThat(boardTwoTurn).isNotNull();
        }
    }

    /** A wait that's interrupted ends with the interrupt restored, and takes no turn. */
    @Test
    void anInterruptedWaitThrowsAndRestoresTheInterrupt() {
        try (var firstTurn = startTurns.awaitTurn(BOARD_1)) {
            currentThread().interrupt();

            assertThatThrownBy(() -> startTurns.awaitTurn(BOARD_1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.interrupted()).isTrue();
        }
    }
}
