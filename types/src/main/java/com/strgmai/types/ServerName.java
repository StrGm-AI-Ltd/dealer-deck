package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.Locale;

/**
 * A DECK server's name. It goes unchanged into DEALER's placement headers and comment, so it has the form that
 * {@link PlacementNameForm} sets, and creating one in another form throws (D432). For example, {@code stub}.
 */
public record ServerName(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = PlacementNameForm.MAX_LENGTH;
    /** The form as a regular expression, which the {@code ServerName} schema in {@code common.yaml} repeats. */
    public static final String PATTERN = PlacementNameForm.PATTERN;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ServerName {
        requireNonNull(value, "value");
        PlacementNameForm.require(value, "A DECK server's name");
    }

    /**
     * This name in lower case. The domain model makes names unique when case is ignored (D306), so two names are the
     * same name when their case-folded forms are equal. The form allows only ASCII letters, so folding them is exact.
     */
    public ServerName caseFolded() {
        return new ServerName(value.toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return value;
    }
}
