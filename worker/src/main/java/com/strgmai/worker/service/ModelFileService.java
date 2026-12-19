package com.strgmai.worker.service;

import static java.util.Comparator.comparing;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.ConfiguredModelFiles;
import com.strgmai.worker.model.ModelFileNames;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * The files of the models in the worker's configuration, as they are on its disk now: a model's file, or, for a GGUF
 * split into shards ({@code name-00001-of-00002.gguf}), every shard. Read on each call, so a file copied or deleted
 * since shows at once.
 */
@Service
public class ModelFileService {
    private final WorkerProperties properties;

    public ModelFileService(final WorkerProperties properties) {
        this.properties = properties;
    }

    /** Each model in the worker's configuration, by name, and whether every file of it is on the disk. */
    public List<ConfiguredModelFiles> modelFiles() {
        return properties.models().entrySet().stream()
                .sorted(comparing(configuredModel -> configuredModel.getKey().value()))
                .map(configuredModel -> new ConfiguredModelFiles(
                        configuredModel.getKey(),
                        missingFile(configuredModel.getValue().file()).isEmpty()
                ))
                .toList();
    }

    /** The first file of the model whose configured file is {@code file} that isn't on the disk; none if all are. */
    public Optional<Path> missingFile(final Path file) {
        return ModelFileNames.filesOf(file).stream()
                .filter(modelFile -> !Files.isRegularFile(modelFile))
                .findFirst();
    }
}
