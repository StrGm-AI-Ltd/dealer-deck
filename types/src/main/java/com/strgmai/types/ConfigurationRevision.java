package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * A worker's configuration revision: a token for the settings that its starts depend on (D426). The worker works it out
 * once, when it starts, and the same settings always give the same revision. DECK compares two revisions for equality
 * only, since a later worker may change their form. When a worker's revision changes, DECK ends its refusals.
 *
 * <p>As worker.yaml says, a revision has 1 to {@value #MAX_LENGTH} characters. Each one is a letter, a digit, a dot, an
 * underscore or a hyphen, so a revision can't forge a log line. Creating one in another form throws. Today's workers
 * send 12 lowercase hexadecimal digits, for example {@code 3f9c2a7b1d04}.
 */
public record ConfigurationRevision(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = 64;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{1," + MAX_LENGTH + "}");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ConfigurationRevision {
        requireNonNull(value, "value");
        if (!TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "A worker's configuration revision must have 1 to %s letters, digits, dots, underscores or hyphens"
                            .formatted(MAX_LENGTH)
            );
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
