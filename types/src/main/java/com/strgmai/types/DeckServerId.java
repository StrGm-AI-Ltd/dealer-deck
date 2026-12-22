package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.UUID;

/**
 * DEALER's id for a DECK server. The server keeps the id in its settings and checks it on every call. For example,
 * {@code 019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f}.
 */
public record DeckServerId(UUID value) implements MicroType<UUID> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public DeckServerId {
        requireNonNull(value, "value");
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
