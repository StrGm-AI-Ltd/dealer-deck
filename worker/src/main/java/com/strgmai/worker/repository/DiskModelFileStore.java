package com.strgmai.worker.repository;

import com.strgmai.worker.service.ModelFileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.stereotype.Repository;

/**
 * The model files on the worker's own disk. They're read on each call, so a file copied or deleted since the last call
 * shows at once.
 */
@Repository
public class DiskModelFileStore implements ModelFileStore {
    @Override
    public boolean holds(final Path modelFile) {
        // llama-server runs as the worker's user, so a file that it can't read counts as missing
        return Files.isRegularFile(modelFile) && Files.isReadable(modelFile);
    }
}
