package com.strgmai.worker;

import com.strgmai.worker.service.ModelFileStore;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A worker's disk for the tests. It holds the model files that a test puts on it, but not the ones that the test loses.
 */
public final class FakeModelFileStore implements ModelFileStore {
    private final Set<Path> modelFiles = ConcurrentHashMap.newKeySet();

    @Override
    public boolean holds(final Path modelFile) {
        return modelFiles.contains(modelFile);
    }

    /** Puts {@code modelFile} on the disk. */
    public void put(final Path modelFile) {
        modelFiles.add(modelFile);
    }

    /** Takes {@code modelFile} off the disk, as a deletion would. */
    public void lose(final Path modelFile) {
        modelFiles.remove(modelFile);
    }
}
