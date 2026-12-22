package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.UUID;

/**
 * A model instance's id, which DECK's database makes. A split model's parts have the same id, each on its own worker.
 * For example, {@code 019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10}.
 */
public record ModelInstanceId(UUID value) implements MicroType<UUID> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ModelInstanceId {
        requireNonNull(value, "value");
    }

    /** Parses an id from its text, such as a path variable. Spring's conversion finds the method by name. */
    public static ModelInstanceId valueOf(final String text) {
        return new ModelInstanceId(UUID.fromString(text));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
