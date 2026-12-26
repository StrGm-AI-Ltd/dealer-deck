package com.strgmai.types;

import java.util.regex.Pattern;

/**
 * The form that a DECK server's name and a profile's id share (D432). Each has 1 to {@value #MAX_LENGTH} characters:
 * a letter or a digit first, then letters, digits, dots, underscores, colons, slashes or hyphens. Both go unchanged
 * into DEALER's placement headers and its placement comment (D431). So neither may hold a space, an equals sign or a
 * line break. Any of them would break the comment's {@code server=… profile=…}, or add a line to the stream.
 */
final class HeaderSafeName {
    static final int MAX_LENGTH = 128;
    private static final Pattern FORM = Pattern.compile(
            "[A-Za-z0-9][A-Za-z0-9._:/-]{0," + (MAX_LENGTH - 1) + "}"
    );

    private HeaderSafeName() {}

    /**
     * Throws when {@code value} doesn't have the form. {@code whatItNames} starts the message, such as "A DECK server's
     * name". The message leaves the value out, since the value may hold a line break.
     */
    static void check(final String value, final String whatItNames) {
        if (!FORM.matcher(value).matches()) {
            final var rule = "%s must have 1 to %s characters: a letter or a digit, "
                    + "then letters, digits, dots, underscores, colons, slashes or hyphens";
            throw new IllegalArgumentException(rule.formatted(whatItNames, MAX_LENGTH));
        }
    }
}
