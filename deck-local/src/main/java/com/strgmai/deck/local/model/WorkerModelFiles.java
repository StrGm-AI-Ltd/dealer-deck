package com.strgmai.deck.local.model;

import com.strgmai.types.WorkerModelName;
import java.util.Set;

/**
 * The models in a worker's configuration, and those whose files are present on its disk (#460): a MAIN part reads its
 * model's files, so it needs them; a HELPER gets its share over the link. Every model with its files present is one of
 * the configured models.
 */
public record WorkerModelFiles(
        Set<WorkerModelName> configuredModelNames,
        Set<WorkerModelName> modelNamesWithFilesPresent
) {
    public WorkerModelFiles {
        configuredModelNames = Set.copyOf(configuredModelNames);
        modelNamesWithFilesPresent = Set.copyOf(modelNamesWithFilesPresent);
        if (!configuredModelNames.containsAll(modelNamesWithFilesPresent)) {
            throw new IllegalArgumentException(
                    "Models with their files present must be configured: %s aren't all in %s"
                            .formatted(modelNamesWithFilesPresent, configuredModelNames)
            );
        }
    }
}
