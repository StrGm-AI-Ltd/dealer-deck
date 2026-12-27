package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.Locale;

/** A DEALER client's name, from DEALER's configuration. For example, {@code agent-a}. */
public record ClientName(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ClientName {
        requireNonNull(value, "value");
    }

    /**
     * This name in lower case. The domain model makes names unique when case is ignored (D306), so two names are the
     * same name when their case-folded forms are equal. Outside ASCII, lower case isn't full case folding: {@code ß}
     * and {@code SS} stay different.
     */
    public ClientName caseFolded() {
        return new ClientName(value.toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return value;
    }
}
