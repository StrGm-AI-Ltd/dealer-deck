package com.strgmai.worker.service;

import static java.lang.Integer.parseInt;
import static java.util.Comparator.comparing;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.ConfiguredModelFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;

/**
 * The files of the models in the worker's configuration, as they are on its disk now: a model's file, or, for a GGUF
 * split into shards ({@code name-00001-of-00002.gguf}), every shard. Read on each call, so a file copied or deleted
 * since shows at once.
 */
@Service
public class ModelFileService {
    /** A shard's file name, as llama.cpp's gguf-split writes it: the model's name, then its number and the count. */
    private static final Pattern SHARD = Pattern.compile("^(.+)-(\\d{5})-of-(\\d{5})\\.gguf$");

    private final WorkerProperties properties;

    public ModelFileService(final WorkerProperties properties) {
        this.properties = properties;
    }

    /** Each model in the worker's configuration, by name, and whether every file of it is on the disk. */
    public List<ConfiguredModelFiles> models() {
        return properties.models().entrySet().stream()
                .sorted(comparing(model -> model.getKey().value()))
                .map(model -> new ConfiguredModelFiles(
                        model.getKey(),
                        missingFile(model.getValue().file()).isEmpty()
                ))
                .toList();
    }

    /** The first file of the model whose configured file is {@code file} that isn't on the disk; none if all are. */
    public Optional<Path> missingFile(final Path file) {
        return filesOf(file).stream()
                .filter(modelFile -> !Files.isRegularFile(modelFile))
                .findFirst();
    }

    /** {@code file}, or, if it's a shard of a GGUF split into shards, every shard of it. */
    static List<Path> filesOf(final Path file) {
        final var shard = SHARD.matcher(file.getFileName().toString());
        if (!shard.matches()) {
            return List.of(file);
        }
        final var shardCount = parseInt(shard.group(3));
        return IntStream.rangeClosed(1, shardCount)
                .mapToObj(shardNumber -> file.resolveSibling(
                        String.format(Locale.ROOT, "%s-%05d-of-%05d.gguf", shard.group(1), shardNumber, shardCount)
                ))
                .toList();
    }
}
