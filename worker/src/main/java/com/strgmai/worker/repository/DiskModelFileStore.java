package com.strgmai.worker.repository;

import com.strgmai.worker.service.ModelFileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.stereotype.Repository;

/** The model files on the worker's own disk, read on each call, so a file copied or deleted since shows at once. */
@Repository
public class DiskModelFileStore implements ModelFileStore {
    @Override
    public boolean holds(final Path modelFile) {
        return Files.isRegularFile(modelFile);
    }
}
