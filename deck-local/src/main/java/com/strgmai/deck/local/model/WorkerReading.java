package com.strgmai.deck.local.model;

import com.strgmai.deck.model.Engine;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.worker.api.model.LinkState;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a worker's program reports of itself at one moment, from one answer.
 *
 * @param freeMemory the GPU memory no instance on it uses, as its program measures it: none on a full board (D408)
 * @param engines the inference engines its program runs. They only narrow what the deployment authorizes on the worker,
 *        and never authorize an engine themselves (D421)
 * @param configurationRevision its configuration's revision: when it changes, the worker's refusals end, since their
 *        cause may be fixed (D426). A worker before worker.yaml 0.5.0 reports none, and its refusals last until DECK
 *        restarts
 * @param linkState whether its link is up: a worker whose link is down takes no part in a split (D429)
 */
public record WorkerReading(
        FreeMemoryBytes freeMemory,
        Set<Engine> engines,
        @Nullable ConfigurationRevision configurationRevision,
        LinkState linkState
) {
    public WorkerReading {
        engines = Set.copyOf(engines);
    }
}
