package com.strgmai.deck.local.model;

import static com.strgmai.worker.api.model.ModelFileState.PRESENT;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.ModelFileState;
import java.util.Map;

/**
 * The models in a worker's configuration, each with the state of its files on the worker's disk (#460): a MAIN part
 * reads its model's files, so it needs them present; a HELPER gets its share over the link. A state this DECK doesn't
 * know is read as missing (D422).
 */
public record WorkerModelFiles(Map<WorkerModelName, ModelFileState> fileStates) {
    public WorkerModelFiles {
        fileStates = Map.copyOf(fileStates);
    }

    /** Whether every file of model {@code modelName} is present, so a MAIN part of it can start here (D419). */
    public boolean holds(final WorkerModelName modelName) {
        return fileStates.get(modelName) == PRESENT;
    }
}
