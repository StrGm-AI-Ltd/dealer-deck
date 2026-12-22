package com.strgmai.worker.service;

import static com.strgmai.worker.api.model.ModelFileState.MISSING;
import static com.strgmai.worker.api.model.ModelFileState.PRESENT;
import static java.util.Comparator.comparing;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.ConfiguredModelFiles;
import com.strgmai.worker.model.ModelFile;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The files of the models in the worker's configuration, as they are on its disk now. A model's files are its file, or
 * every shard of a GGUF split into shards ({@link ModelFile}). They're read on each call, so a file copied or deleted
 * since the last call shows at once.
 */
@Service
public class ModelFileService {
    private static final Logger log = LoggerFactory.getLogger(ModelFileService.class);

    private final WorkerProperties properties;
    private final ModelFileStore modelFileStore;

    /** At the worker's start, warns of each configured model whose files aren't all on the disk. */
    public ModelFileService(
            final WorkerProperties properties,
            final ModelFileStore modelFileStore
    ) {
        this.properties = properties;
        this.modelFileStore = modelFileStore;
        properties.models().forEach((modelName, workerModel) -> missingFile(workerModel.file())
                .ifPresent(missingFile -> log.warn(
                        "Model {}'s files aren't all on this worker, so it can't run a main instance of it: {} is missing",
                        modelName,
                        missingFile
                )));
    }

    /** Each model in the worker's configuration, by name, and whether every file of it is on the disk. */
    public List<ConfiguredModelFiles> modelFiles() {
        final var allModelFiles = properties.models().entrySet().stream()
                .sorted(comparing(configuredModel -> configuredModel.getKey().value()))
                .map(configuredModel -> new ConfiguredModelFiles(
                        configuredModel.getKey(),
                        missingFile(configuredModel.getValue().file()).isEmpty() ? PRESENT : MISSING
                ))
                .toList();
        log.debug("Model files: {}", allModelFiles);
        return allModelFiles;
    }

    /** The first of {@code modelFile}'s files that isn't on the disk, or none if every file is there. */
    public Optional<Path> missingFile(final ModelFile modelFile) {
        return modelFile.files().stream()
                .filter(file -> !modelFileStore.holds(file))
                .findFirst();
    }
}
