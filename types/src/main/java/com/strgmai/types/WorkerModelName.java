package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * A model's name as DECK and its workers use it: a LOCAL profile's upstream model name (D403). A worker's configuration
 * gives this name to each model that the worker runs itself.
 *
 * <p>As worker.yaml says, the name has 1 to {@value #MAX_LENGTH} characters. Each one is a letter, a digit, a dot, an
 * underscore or a hyphen. Creating a name in another form throws. So a name that could forge a log line or fill a
 * worker's state file never gets in. For example, {@code qwen4-35b-a3b}.
 */
public record WorkerModelName(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = 128;
    private static final Pattern NAME_CHARACTERS = Pattern.compile("[A-Za-z0-9._-]+");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public WorkerModelName {
        requireNonNull(value, "value");
        if (!isWorkerModelName(value)) {
            throw new IllegalArgumentException(
                    "A worker's model name must have 1 to %s letters, digits, dots, underscores or hyphens"
                            .formatted(MAX_LENGTH)
            );
        }
    }

    /**
     * Whether {@code value} can be a worker's model name: 1 to {@value #MAX_LENGTH} letters, digits, dots, underscores
     * or hyphens.
     */
    public static boolean isWorkerModelName(final String value) {
        return value.length() <= MAX_LENGTH && NAME_CHARACTERS.matcher(value).matches();
    }

    @Override
    public String toString() {
        return value;
    }
}
