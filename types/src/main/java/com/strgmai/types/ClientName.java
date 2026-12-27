package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/** A DEALER client's name, from DEALER's configuration. For example, {@code agent-a}. */
public record ClientName(String value)
        implements MicroType<String>, CaseInsensitiveName<ClientName> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ClientName {
        requireNonNull(value, "value");
    }

    @Override
    public ClientName caseFolded() {
        return new ClientName(CaseInsensitiveName.caseFolded(value));
    }

    @Override
    public String toString() {
        return value;
    }
}
