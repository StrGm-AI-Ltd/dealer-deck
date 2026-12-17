package com.strgmai.worker.repository;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.StoredInstance;
import com.strgmai.worker.service.InstanceStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@link InstanceStore} in a JSON file. Each save replaces the whole file in one step, so a crash leaves the old
 * file or the new one, never half of one.
 */
@Repository
public class JsonFileInstanceStore implements InstanceStore {
    private static final Logger log = LoggerFactory.getLogger(JsonFileInstanceStore.class);
    private static final TypeReference<List<StoredInstance>> INSTANCES = new TypeReference<>() {};

    private final WorkerProperties properties;
    private final ObjectMapper mapper;

    public JsonFileInstanceStore(final WorkerProperties properties, final ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    @Override
    public List<StoredInstance> load() {
        if (!Files.exists(properties.stateFile())) {
            log.info(
                    "No instances to read: {} doesn't exist yet, so this is the worker's first run",
                    properties.stateFile()
            );
            return List.of();
        }
        try {
            final List<StoredInstance> instances = mapper.readValue(
                    Files.readString(properties.stateFile()),
                    INSTANCES
            );
            log.info("Read {} instances from {}", instances.size(), properties.stateFile());
            return instances;
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The worker's instances can't be read from " + properties.stateFile(),
                    exception
            );
        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "The worker's instances in " + properties.stateFile() + " aren't what it saved",
                    exception
            );
        }
    }

    @Override
    public void save(final List<StoredInstance> instances) {
        final var stateFile = properties.stateFile();
        try {
            final var directory = stateFile.toAbsolutePath().getParent();
            Files.createDirectories(directory);
            final var newFile = Files.createTempFile(
                    directory,
                    stateFile.getFileName().toString(),
                    ".new"
            );
            Files.writeString(newFile, mapper.writeValueAsString(instances));
            Files.move(newFile, stateFile, ATOMIC_MOVE, REPLACE_EXISTING);
            log.debug("Saved {} instances to {}", instances.size(), stateFile);
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "The worker's instances can't be saved to " + stateFile,
                    exception
            );
        }
    }
}
