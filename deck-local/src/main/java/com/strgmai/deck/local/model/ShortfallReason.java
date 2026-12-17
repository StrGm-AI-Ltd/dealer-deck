package com.strgmai.deck.local.model;

import static java.util.Objects.requireNonNull;

import com.strgmai.types.MicroType;

/**
 * Why a worker can't take a new instance now, by a fresh reading of its real free memory (D408, D411), for the log and
 * the lease's next placement. Not blank: creating one otherwise throws. For example, {@code worker board-1 gave no
 * reading of its free memory}.
 */
public record ShortfallReason(String value) implements MicroType<String> {
    public ShortfallReason {
        requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("A shortfall's reason must not be blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
