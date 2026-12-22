package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * The memory in bytes that a worker has free now. It's zero or more, since a full board has none. Creating one below
 * zero throws. For example, {@code 15728640000} (about 14.6 GiB).
 */
public record FreeMemoryBytes(Long value) implements MicroType<Long> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public FreeMemoryBytes {
        requireNonNull(value, "value");
        if (value < 0) {
            throw new IllegalArgumentException(
                    "Free memory can't be below zero, not " + value
            );
        }
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
