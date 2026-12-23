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
import java.util.Map;
import java.util.stream.Stream;

/**
 * Works out a worker's configuration revision (D426) from the settings that its starts run with. Those are its models,
 * each with its file, its maximum context and its arguments, and its helpers' arguments.
 * <p>
 * Today only two of those settings can make the worker refuse a start. One is a model's name, which the configuration
 * may not hold, and the other is the model's maximum context. The others are in because they're what a start runs
 * with, and a later engine (#204) may refuse a start for one of them. A change to one that caused no refusal costs at
 * most one more refused start. Settings that a start doesn't run with, such as the log folder, stay out.
 * <p>
 * The settings are written in one canonical form: the models in their names' order, and each value after its length.
 * So the same settings always give the same text, on any machine, and two different settings never do. The revision
 * is the first {@value #REVISION_DIGITS} hexadecimal digits of that text's SHA-256: one form of the opaque token that
 * worker.yaml allows.
 */
final class ConfigurationRevisions {
    /** How many hexadecimal digits of the hash make the revision. */
    static final int REVISION_DIGITS = 12;

    private ConfigurationRevisions() {}

    static ConfigurationRevision revisionOf(
            final Map<WorkerModelName, WorkerModel> models,
            final List<String> helperArgs
    ) {
        final var canonicalModels = models.entrySet().stream()
                .sorted(comparingByKey(comparing(WorkerModelName::value)))
                .map(configuredModel -> canonicalModel(
                        configuredModel.getKey(),
                        configuredModel.getValue()
                ));
        final var canonicalForm = Stream.concat(
                        canonicalModels,
                        Stream.of(canonicalList("helper-args", helperArgs))
                )
                .collect(joining("\n"));
        final var digits = HexFormat.of().formatHex(sha256(canonicalForm));
        return new ConfigurationRevision(digits.substring(0, REVISION_DIGITS));
    }

    private static String canonicalModel(final WorkerModelName modelName, final WorkerModel model) {
        return String.join(
                " ",
                canonicalSetting("model", modelName.value()),
                canonicalSetting("file", model.file().value().toString()),
                canonicalSetting("max-context-window", String.valueOf(model.maxContextWindow())),
                canonicalList("main-args", model.mainArgs())
        );
    }

    /** {@code value} after its setting's name and its length, so the next value can't be read as part of it. */
    private static String canonicalSetting(final String settingName, final String value) {
        return "%s %s:%s".formatted(settingName, value.length(), value);
    }

    /** {@code values} after their setting's name and their count, each after its length. */
    private static String canonicalList(final String settingName, final List<String> values) {
        final var nameAndCount = "%s %s ".formatted(settingName, values.size());
        return values.stream()
                .map(value -> "%s:%s".formatted(value.length(), value))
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
