package com.strgmai.worker.model;

import static java.lang.Integer.parseInt;
import static java.util.Objects.requireNonNull;

import com.strgmai.types.MicroType;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * A model's file, as a worker's configuration names it: a GGUF file, or the first shard of a GGUF split into shards.
 * llama.cpp's gguf-split names the first shard {@code <name>-00001-of-00003.gguf}. llama.cpp loads such a model only
 * from its first shard. So creating this record throws for any other shard, a count of none, or a number above the
 * count.
 */
public record ModelFile(Path value) implements MicroType<Path> {
    private static final Pattern SHARD_FILE_NAME = Pattern.compile(
            "^(?<baseName>.+)-(?<shardNumber>\\d{5})-of-(?<shardCount>\\d{5})\\.gguf$"
    );

    public ModelFile {
        requireNonNull(value, "value");
        final var shardMatch = SHARD_FILE_NAME.matcher(value.getFileName().toString());
        if (shardMatch.matches() && !isAFirstShardOfAtLeastOne(shardMatch)) {
            throw new IllegalArgumentException(
                    "A model split into shards is named by its first shard, which llama.cpp loads it from, not by %s"
                            .formatted(value)
            );
        }
    }

    private static boolean isAFirstShardOfAtLeastOne(final Matcher shardMatch) {
        return parseInt(shardMatch.group("shardNumber")) == 1 && parseInt(shardMatch.group("shardCount")) >= 1;
    }

    /** The configured path, as Spring binds a configuration value: from its text. */
    public static ModelFile valueOf(final String path) {
        return new ModelFile(Path.of(path));
    }

    /** The model's files: this file, or every shard if this file is a first shard. */
    public List<Path> files() {
        final var shardMatch = SHARD_FILE_NAME.matcher(value.getFileName().toString());
        if (!shardMatch.matches()) {
            return List.of(value);
        }
        final var shardCount = parseInt(shardMatch.group("shardCount"));
        return IntStream.rangeClosed(1, shardCount)
                .mapToObj(shardNumber -> value.resolveSibling(String.format(
                        Locale.ROOT,
                        "%s-%05d-of-%05d.gguf",
                        shardMatch.group("baseName"),
                        shardNumber,
                        shardCount
                )))
                .toList();
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
