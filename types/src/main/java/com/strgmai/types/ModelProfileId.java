package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * A model profile's id, unique on its DECK server. It goes unchanged into DEALER's placement headers and comment, so it
 * has the form that {@link HeaderSafeName} sets, and creating one in another form throws (D432). For example,
 * {@code small-a}.
 */
public record ModelProfileId(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ModelProfileId {
        requireNonNull(value, "value");
        HeaderSafeName.check(value, "A profile's id");
    }

    @Override
    public String toString() {
        return value;
    }
}
