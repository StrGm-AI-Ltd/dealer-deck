package com.strgmai.deck.local.service;

import static java.lang.Thread.currentThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.deck.model.WorkerId;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** One start at a time on each worker, held while the start runs, in the order the starts asked (D411). */
@Tag("concurrency")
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

    /** A split's start holds every worker's turn while it runs: a start on one of them waits until it has ended (D415). */
    @Test
    void aSplitStartHoldsEveryWorkersTurnWhileItRuns() throws InterruptedException {
        final var splitMayEnd = new CountDownLatch(1);
        final var otherRan = new AtomicBoolean();
        final var split = Thread.ofVirtual().start(() -> startTurns.runInTurns(List.of(BOARD_2, BOARD_1), () -> {
            awaitQuietly(splitMayEnd);
            return null;
        }));
        await().until(() -> split.getState() == Thread.State.WAITING);
        final var other = Thread.ofVirtual().start(() -> startTurns.runInTurn(BOARD_2, () -> {
            otherRan.set(true);
            return null;
        }));

        Thread.sleep(A_MOMENT);
        assertThat(otherRan).isFalse();
        splitMayEnd.countDown();
        await().untilTrue(otherRan);
        split.join();
        other.join();
    }

    /**
     * A split takes its workers' turns in worker-id order, whatever order it names them in, so it never holds one turn
     * while it waits for another that a start holding that one waits for. Here it names board 2 first, but waits for
     * board 1's turn without taking board 2's, which a start on board 2 then takes at once.
     */
    @Test
    void aSplitTakesItsWorkersTurnsInWorkerIdOrder() throws InterruptedException {
        final var board1MayEnd = new CountDownLatch(1);
        final var startOnBoard1 = Thread.ofVirtual().start(() -> startTurns.runInTurn(BOARD_1, () -> {
            awaitQuietly(board1MayEnd);
            return null;
        }));
        await().until(() -> startOnBoard1.getState() == Thread.State.WAITING);
        final var split = Thread.ofVirtual().start(() -> startTurns.runInTurns(List.of(BOARD_2, BOARD_1), () -> null));
        await().until(() -> split.getState() == Thread.State.WAITING);

        assertThat(startTurns.runInTurn(BOARD_2, () -> "ran at once")).isEqualTo("ran at once");
        board1MayEnd.countDown();
        startOnBoard1.join();
        split.join();
    }

    /** A split's start that fails gives every turn back. */
    @Test
    void aSplitStartThatFailsGivesEveryTurnBack() {
        assertThatThrownBy(() -> startTurns.runInTurns(List.of(BOARD_1, BOARD_2), () -> {
            throw new IllegalStateException("the split failed");
        }))
                .hasMessage("the split failed");

        assertThat(startTurns.runInTurn(BOARD_1, () -> "next on board 1")).isEqualTo("next on board 1");
        assertThat(startTurns.runInTurn(BOARD_2, () -> "next on board 2")).isEqualTo("next on board 2");
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
