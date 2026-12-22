package com.strgmai.worker.service;

import java.nio.file.Path;

/** The worker's disk, but only for the model files in its configuration (#460). */
public interface ModelFileStore {
    /**
     * Whether {@code modelFile} is on the disk now, as a file that the worker can read. A directory under its name
     * isn't such a file.
     */
    boolean holds(Path modelFile);
}
