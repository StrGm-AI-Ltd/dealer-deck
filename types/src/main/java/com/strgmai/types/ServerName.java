package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * A DECK server's name. It goes unchanged into DEALER's placement headers and comment, so it has the form that
 * {@link PlacementNameForm} sets, and creating one in another form throws (D432). For example, {@code stub}.
 */
public record ServerName(String value)
        implements MicroType<String>, CaseInsensitiveName<ServerName> {
    public static final int MAX_LENGTH = PlacementNameForm.MAX_LENGTH;
    /** The form as a regular expression, which the {@code ServerName} schema in {@code common.yaml} repeats. */
    public static final String PATTERN = PlacementNameForm.PATTERN;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ServerName {
        requireNonNull(value, "value");
        PlacementNameForm.require(value, "A DECK server's name");
    }

    @Override
    public ServerName caseFolded() {
        return new ServerName(CaseInsensitiveName.caseFolded(value));
    }

    @Override
    public String toString() {
        return value;
    }
}
