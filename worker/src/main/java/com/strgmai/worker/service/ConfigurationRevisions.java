package com.strgmai.worker.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Comparator.comparing;
import static java.util.Map.Entry.comparingByKey;
import static java.util.stream.Collectors.joining;

import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Works out a worker's configuration revision (D426) from the settings that its starts depend on. These are its
 * models, each with its file, its maximum context and its arguments, and its helpers' arguments. A start is refused
 * for one of them: a model that the configuration doesn't name, or a context over a model's maximum. Other settings,
 * such as the log folder, can't end a refusal. So they stay out, since a change to them would end refusals for nothing.
 *
 * <p>The settings are written in one canonical form: the models in their names' order, and each value after its
 * length, in the root locale's digits. So the same settings always give the same text, on any machine, and two
 * different settings never do. The revision is the first {@value ConfigurationRevision#LENGTH} hexadecimal digits of
 * that text's SHA-256.
 */
final class ConfigurationRevisions {
    private ConfigurationRevisions() {}

    static ConfigurationRevision of(
            final Map<WorkerModelName, WorkerModel> models,
            final List<String> helperArgs
    ) {
        final var canonicalForm = Stream.concat(
                        models.entrySet().stream()
                                .sorted(comparingByKey(comparing(WorkerModelName::value)))
                                .map(model -> canonicalModel(model.getKey(), model.getValue())),
                        Stream.of(canonicalValues("helper-args", helperArgs))
                )
                .collect(joining("\n"));
        final var digits = HexFormat.of().formatHex(sha256(canonicalForm));
        return new ConfigurationRevision(digits.substring(0, ConfigurationRevision.LENGTH));
    }

    private static String canonicalModel(final WorkerModelName name, final WorkerModel model) {
        return String.join(
                " ",
                canonicalValue("model", name.value()),
                canonicalValue("file", model.file().value().toString()),
                canonicalValue("max-context-window", String.valueOf(model.maxContextWindow())),
                canonicalValues("main-args", model.mainArgs())
        );
    }

    /** {@code value} after its name and its length, so the next value can't be read as part of it. */
    private static String canonicalValue(final String name, final String value) {
        return String.format(Locale.ROOT, "%s %d:%s", name, value.length(), value);
    }

    private static String canonicalValues(final String name, final List<String> values) {
        final var nameAndCount = String.format(Locale.ROOT, "%s %d ", name, values.size());
        return values.stream()
                .map(value -> String.format(Locale.ROOT, "%d:%s", value.length(), value))
                .collect(joining(" ", nameAndCount, ""));
    }

    private static byte[] sha256(final String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8));
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Every Java runtime has SHA-256", exception);
        }
    }
}
