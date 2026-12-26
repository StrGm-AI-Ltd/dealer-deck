package com.strgmai.types;

import java.util.regex.Pattern;

/**
 * The form of the names that a placement carries: a DECK server's name and a profile's name (D432). Each has 1 to
 * {@value #MAX_LENGTH} characters: a letter or a digit first, then letters, digits, dots, underscores, colons, slashes
 * or hyphens. The letters and digits are ASCII only. Both names go unchanged into DEALER's placement headers and its
 * placement comment (D431). So neither may hold a space, an equals sign or a line break. Any of them would break the
 * comment's {@code server=… profile=…}, or add a line to the stream.
 * <p>
 * The form doesn't make a name safe as one segment of a URL's path, or as a file name: it allows {@code /} and
 * {@code ..}.
 */
final class PlacementNameForm {
    static final int MAX_LENGTH = 128;
    /**
     * The form as a regular expression. The schemas in {@code common.yaml} and DECK's migration {@code V5} hold the
     * same text, and DECK's tests check each copy against it.
     */
    static final String PATTERN = "^[A-Za-z0-9][A-Za-z0-9._:/-]{0," + (MAX_LENGTH - 1) + "}$";
    private static final Pattern FORM = Pattern.compile(PATTERN);

    private PlacementNameForm() {}

    /**
     * Throws when {@code value} doesn't have the form. {@code subject} starts the message, such as "A DECK server's
     * name". The message leaves the value out, since the value may hold a line break.
     */
    static void require(final String value, final String subject) {
        if (!FORM.matcher(value).matches()) {
            final var rule = "%s must have 1 to %s characters: a letter or a digit, "
                    + "then letters, digits, dots, underscores, colons, slashes or hyphens";
            throw new IllegalArgumentException(rule.formatted(subject, MAX_LENGTH));
        }
    }
}
