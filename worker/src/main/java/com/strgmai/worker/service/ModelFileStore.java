package com.strgmai.worker.service;

import java.nio.file.Path;

/** The worker's disk, as far as the model files in its configuration go (#460). */
public interface ModelFileStore {
    /** Whether {@code modelFile} is on the disk now, as a file the worker can read: a directory under its name isn't one. */
    boolean holds(Path modelFile);
}
