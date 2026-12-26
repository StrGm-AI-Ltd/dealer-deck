package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * A DECK server's name. It goes unchanged into DEALER's placement headers and comment, so it has the form that
 * {@link HeaderSafeName} sets, and creating one in another form throws (D432). For example, {@code stub}.
 */
public record ServerName(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ServerName {
        requireNonNull(value, "value");
        HeaderSafeName.check(value, "A DECK server's name");
    }

    @Override
    public String toString() {
        return value;
    }
}
