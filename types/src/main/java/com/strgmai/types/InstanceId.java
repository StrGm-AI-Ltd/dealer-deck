package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.UUID;

/**
 * A model instance's id, which DECK makes. A split model's parts have the same id, each on its own worker. For example,
 * {@code 019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10}.
 */
public record InstanceId(UUID value) implements MicroType<UUID> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public InstanceId {
        requireNonNull(value, "value");
    }

    /** Parses an id from its text, such as a path variable; Spring's conversion finds it by name. */
    public static InstanceId valueOf(final String text) {
        return new InstanceId(UUID.fromString(text));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
