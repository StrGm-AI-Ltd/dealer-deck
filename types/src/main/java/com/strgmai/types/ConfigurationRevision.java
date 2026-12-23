package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import java.util.regex.Pattern;

/**
 * A worker's configuration revision: a short hash of the settings that its starts depend on, its models and its
 * helpers' arguments. The worker works it out once, at startup, and the same settings always give the same revision.
 * So a new revision means a changed configuration, and DECK ends that worker's refusals (D426).
 *
 * <p>As worker.yaml says, a revision is {@value #LENGTH} lowercase hexadecimal digits. Creating one in another form
 * throws. For example, {@code 3f9c2a7b1d04}.
 */
public record ConfigurationRevision(String value) implements MicroType<String> {
    public static final int LENGTH = 12;
    private static final Pattern HEX_DIGITS = Pattern.compile("[0-9a-f]{" + LENGTH + "}");

    public ConfigurationRevision {
        requireNonNull(value, "value");
        if (!HEX_DIGITS.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "A worker's configuration revision must be %s lowercase hexadecimal digits"
                            .formatted(LENGTH)
            );
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
