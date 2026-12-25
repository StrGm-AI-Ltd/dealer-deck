package com.strgmai.deck.local.acceptance;

import static com.strgmai.worker.api.model.LinkState.UP;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The boards the scenarios have, by their workers' names, and the files a deployment keeps for them: the key of each
 * worker's program, and of the inference servers it runs. "board-1" is the deployment's from the start; "board-2" is
 * the one a scenario adds.
 */
final class StandInBoards {
    static final String INFERENCE_KEY = "the-inference-key";
    private static final String WORKER_KEY = "the-worker-key";
    private static final Map<String, StandInBoard> BOARDS = Map.of(
            "board-1", new StandInBoard(),
            "board-2", new StandInBoard()
    );
    /** The deployment's files: its migrations and its workers' key files. */
    static final Path DEPLOYMENT = deploymentDirectory();

    private StandInBoards() {}

    static StandInBoard board(final String workerName) {
        final var board = BOARDS.get(workerName);
        if (board == null) {
            throw new IllegalArgumentException("No stand-in board for worker " + workerName);
        }
        return board;
    }

    /**
     * Has every board start over: it lists no instances, so DECK records those of earlier scenarios as gone when it next
     * reconciles, and it reads its usual free memory.
     */
    static void startOver() {
        BOARDS.values().forEach(board -> {
            board.listsNoInstances();
            board.readsFreeMemory(StandInBoard.BOARD_FREE_MEMORY_BYTES);
            board.readsItsLink(UP);
            board.holdsTheModelsFiles(true);
        });
    }

    /** Has every board's worker list the instances it runs, as DECK will find them when it next reconciles. */
    static void listTheInstancesTheyRun() {
        BOARDS.values().forEach(StandInBoard::listsTheInstancesItRuns);
    }

    /** The file of the key that worker {@code workerName}'s program takes. */
    static Path workerKeyFile(final String workerName) {
        return keyFile(workerName + ".key", WORKER_KEY);
    }

    /** The file of the key that the inference servers on worker {@code workerName} take. */
    static Path inferenceKeyFile(final String workerName) {
        return keyFile(workerName + "-inference.key", INFERENCE_KEY);
    }

    private static Path keyFile(
            final String fileName,
            final String key
    ) {
        try {
            return Files.writeString(DEPLOYMENT.resolve(fileName), key);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Path deploymentDirectory() {
        try {
            return Files.createTempDirectory("deck-local-acceptance");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
