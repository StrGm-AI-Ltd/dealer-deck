package com.strgmai.worker.model;

import static java.lang.Integer.parseInt;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * A model's files, from the file its configuration names: that file, or every shard of a GGUF split into shards. llama.cpp's
 * gguf-split names them {@code <name>-00001-of-00003.gguf}, and llama.cpp loads such a model only from its first shard.
 */
public final class ModelFileNames {
    /** A shard's file name: the model's name, then the shard's number and the count, five digits each. */
    private static final Pattern SHARD_FILE_NAME = Pattern.compile(
            "^(.+)-(\\d{5})-of-(\\d{5})\\.gguf$"
    );

    private ModelFileNames() {}

    /**
     * The files of the model whose configuration names {@code configuredFile}: every shard, if it's a first shard. Throws for
     * any other shard, a count of none, or a number above the count, since llama.cpp couldn't load the model from it.
     */
    public static List<Path> filesOf(final Path configuredFile) {
        final var shardFileName = SHARD_FILE_NAME.matcher(configuredFile.getFileName().toString());
        if (!shardFileName.matches()) {
            return List.of(configuredFile);
        }
        final var shardCount = parseInt(shardFileName.group(3));
        if (parseInt(shardFileName.group(2)) != 1 || shardCount < 1) {
            throw new IllegalArgumentException(
                    "A model split into shards is named by its first shard, which llama.cpp loads it from, not by %s"
                            .formatted(configuredFile)
            );
        }
        return IntStream.rangeClosed(1, shardCount)
                .mapToObj(shardNumber -> configuredFile.resolveSibling(String.format(
                        Locale.ROOT,
                        "%s-%05d-of-%05d.gguf",
                        shardFileName.group(1),
                        shardNumber,
                        shardCount
                )))
                .toList();
    }
}
