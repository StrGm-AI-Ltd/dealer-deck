package com.strgmai.deck.model;

import static com.strgmai.deck.model.LifecycleState.ACTIVE;

import com.strgmai.types.MemoryBytes;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

/**
 * One board of the LOCAL server, with the program that starts and stops its inference servers.
 *
 * @param address the program's base URL
 * @param keyFile the file that the program's key is read from
 * @param memoryBytes the memory that its models can use in all, which the deployment sets. Its free memory changes:
 *        it's this memory less every instance's part on the worker, an idle instance's part included. Stopping an
 *        idle instance frees its part
 * @param inferenceKeyFiles for each engine that the deployment authorizes on it, the file that its inference servers'
 *        key is read from
 */
public record Worker(
        WorkerId id,
        WorkerName name,
        URI address,
        Path keyFile,
        MemoryBytes memoryBytes,
        LifecycleState state,
        Map<Engine, Path> inferenceKeyFiles
) {
    public Worker {
        inferenceKeyFiles = Map.copyOf(inferenceKeyFiles);
    }

    /**
     * Whether it could hold an instance that needs {@code needs} on its own. The worker could hold it if it may take
     * new instances of the engine and has that much memory in all.
     */
    public boolean couldHold(final LocalProfileNeeds needs) {
        return mayRun(needs.engine()) && memoryBytes.value() >= needs.memoryBytes().value();
    }

    /**
     * Whether the deployment lets it take new instances of a profile that needs {@code engine}: it's active, and the
     * deployment authorizes the engine on it. Whether its program runs that engine is the program's own report (D421).
     */
    public boolean mayRun(final Engine engine) {
        return state == ACTIVE && inferenceKeyFiles.containsKey(engine);
    }
}
