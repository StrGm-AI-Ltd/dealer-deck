package com.strgmai.deck.model;

import static java.util.Objects.requireNonNull;

import com.strgmai.types.MicroType;

/**
 * A worker's name, unique on its server ignoring case. Not blank: creating one otherwise throws. For example,
 * {@code board-1}.
 */
public record WorkerName(String value) implements MicroType<String> {
    public WorkerName {
        requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("A worker's name must not be blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
