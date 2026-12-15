package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * An amount of memory, in bytes, that a worker has, a profile needs, or a model instance's part takes: always positive.
 * Creating one that isn't throws. For example, {@code 6442450944} (6 GiB).
 */
public record MemoryBytes(Long value) implements MicroType<Long> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public MemoryBytes {
        requireNonNull(value, "value");
        if (value <= 0) {
            throw new IllegalArgumentException(
                    "An amount of memory must be positive, not " + value
            );
        }
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
