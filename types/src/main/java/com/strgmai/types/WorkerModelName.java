package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * A model's name as DECK and its workers use it: a LOCAL profile's upstream model name (D403), which a worker's
 * configuration gives each model it runs itself. Letters, digits, dots, underscores and hyphens, at most
 * {@value #MAX_LENGTH} of them, as worker.yaml says: creating one otherwise throws, so a name that could forge a log line
 * or fill a worker's state file never gets in. For example, {@code qwen4-35b-a3b}.
 */
public record WorkerModelName(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = 128;
    private static final Pattern NAME_CHARACTERS = Pattern.compile("[A-Za-z0-9._-]+");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public WorkerModelName {
        requireNonNull(value, "value");
        if (value.length() > MAX_LENGTH || !NAME_CHARACTERS.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "A worker's model name must have 1 to %s letters, digits, dots, underscores or hyphens"
                            .formatted(MAX_LENGTH)
            );
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
