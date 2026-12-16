package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.model.WorkerId;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** One start at a time on each worker, held while the start runs, in the order the starts asked (D411). */
class StartTurnsTest {
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    /** Long enough for a start that isn't waiting to have run. */
    private static final Duration A_MOMENT = Duration.ofMillis(200);

    private final StartTurns startTurns = new StartTurns();

    @Test
    void aSecondStartOnAWorkerRunsOnlyOnceTheFirstHasEnded() throws InterruptedException {
        final var firstMayEnd = new CountDownLatch(1);
        final var secondRan = new AtomicBoolean();
        final var first = Thread.ofVirtual().start(() -> startTurns.runInTurn(BOARD_1, () -> {
            awaitQuietly(firstMayEnd);
            return null;
        }));
        await().until(() -> first.getState() == Thread.State.WAITING);
        final var second = Thread.ofVirtual().start(() -> startTurns.runInTurn(BOARD_1, () -> {
            secondRan.set(true);
            return null;
        }));

        Thread.sleep(A_MOMENT);
        assertThat(secondRan).isFalse();
        firstMayEnd.countDown();
        await().untilTrue(secondRan);
        first.join();
        second.join();
    }

    @Test
    void anotherWorkersStartDoesntWait() {
        final String result = startTurns.runInTurn(BOARD_1, () -> startTurns.runInTurn(BOARD_2, () -> "ran"));

        assertThat(result).isEqualTo("ran");
    }

    /** A start that fails gives its turn back too, so the next start on the worker runs. */
    @Test
    void aStartThatFailsGivesItsTurnBack() {
        assertThatThrownBy(() -> startTurns.runInTurn(BOARD_1, () -> {
            throw new IllegalStateException("the start failed");
        }))
                .hasMessage("the start failed");

        assertThat(startTurns.runInTurn(BOARD_1, () -> "next")).isEqualTo("next");
    }

    /** A wait that's interrupted runs nothing, and throws, with the interrupt restored. */
    @Test
    void anInterruptedWaitRunsNothingAndRestoresTheInterrupt() {
        final var ran = new AtomicBoolean();
        startTurns.runInTurn(BOARD_1, () -> {
            currentThread().interrupt();
            assertThatThrownBy(() -> startTurns.runInTurn(BOARD_1, () -> {
                ran.set(true);
                return null;
            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.interrupted()).isTrue();
            return null;
        });

        assertThat(ran).isFalse();
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
