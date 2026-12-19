package com.strgmai.deck.local.model;

import com.strgmai.types.WorkerModelName;
import java.util.Set;

/**
 * The models in a worker's configuration, and those whose files are on its disk (#460). A helper part needs only its
 * model in the configuration; a main part, or a model on one worker, reads the model's file, so it needs both.
 */
public record WorkerModels(Set<WorkerModelName> configured, Set<WorkerModelName> withFiles) {
    public WorkerModels {
        configured = Set.copyOf(configured);
        withFiles = Set.copyOf(withFiles);
    }
}
