package com.strgmai.worker.exception;

import com.strgmai.types.WorkerModelName;
import java.nio.file.Path;

/**
 * A main instance of a model whose files aren't on this worker's disk: unlike the other refused starts, one a copy of
 * the files can lift, so worker.yaml gives it a code of its own, {@code model_files_missing}.
 */
public class ModelFilesMissingException extends RuntimeException {
    public ModelFilesMissingException(final WorkerModelName modelName, final Path missingFile) {
        super("Model %s's file isn't on this worker: %s is missing".formatted(
                modelName,
                missingFile
        ));
    }
}
