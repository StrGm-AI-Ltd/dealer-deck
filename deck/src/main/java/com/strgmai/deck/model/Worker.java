package com.strgmai.deck.model;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

/**
 * One board of the LOCAL server, with the program that starts and stops its inference servers.
 *
 * @param address the program's base URL
 * @param keyFile the file the program's key is read from
 * @param memoryBytes the memory its models can use in all, which the deployment sets; its free memory, which changes,
 *        is this less every instance's part on it, an idle instance's included, which stopping that instance frees
 * @param inferenceKeyFiles for each engine it runs, the file its inference servers' key is read from
 */
public record Worker(
        WorkerId id,
        WorkerName name,
        URI address,
        Path keyFile,
        long memoryBytes,
        LifecycleState state,
        Map<Engine, Path> inferenceKeyFiles
) {
    public Worker {
        inferenceKeyFiles = Map.copyOf(inferenceKeyFiles);
    }

    /** Whether it may take new instances of a profile that needs {@code engine}. */
    public boolean runs(final Engine engine) {
        return state == LifecycleState.ACTIVE && inferenceKeyFiles.containsKey(engine);
    }
}
