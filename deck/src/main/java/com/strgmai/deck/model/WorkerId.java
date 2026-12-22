package com.strgmai.deck.model;

import static java.util.Objects.requireNonNull;

import com.strgmai.types.MicroType;
import java.util.UUID;

/**
 * A worker's id, which the deployment's migrations give it. For example, {@code 019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f7}.
 */
public record WorkerId(UUID value) implements MicroType<UUID> {
    public WorkerId {
        requireNonNull(value, "value");
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
