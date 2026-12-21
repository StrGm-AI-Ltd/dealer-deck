package com.strgmai.deck.local.model;

import static com.strgmai.worker.api.model.ModelFileState.PRESENT;

import com.strgmai.types.ModelName;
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

    /**
     * Whether every file of the model a LOCAL profile names by {@code upstreamModelName}, the name its workers'
     * configuration gives it (D403), is present, so a MAIN part of it can start here (D419). A name no worker's
     * configuration could have names no model here.
     */
    public boolean holds(final ModelName upstreamModelName) {
        return fileStates.entrySet().stream()
                .anyMatch(fileState -> fileState.getKey().value().equals(upstreamModelName.value())
                        && fileState.getValue() == PRESENT);
    }
}
