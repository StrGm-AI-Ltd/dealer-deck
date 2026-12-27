package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * A model profile's name, unique on its DECK server. DECK's API uses it as the profile's id. It goes unchanged into
 * DEALER's placement headers and comment, so it has the form that {@link PlacementNameForm} sets, and creating one in
 * another form throws (D432). For example, {@code small-a}.
 */
public record ModelProfileId(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = PlacementNameForm.MAX_LENGTH;
    /**
     * The form as a regular expression, which the {@code ModelProfileId} schema in {@code common.yaml} and DECK's
     * {@code CHECK} on a profile's name repeat.
     */
    public static final String PATTERN = PlacementNameForm.PATTERN;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ModelProfileId {
        requireNonNull(value, "value");
        PlacementNameForm.require(value, "A profile's name");
    }

    @Override
    public String toString() {
        return value;
    }
}
