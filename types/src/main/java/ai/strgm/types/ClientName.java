package ai.strgm.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;
import java.util.regex.Pattern;

/**
 * A DEALER client's name: 1 to {@value #MAX_LENGTH} lowercase letters, digits and hyphens, starting with a letter or a
 * digit. It's part of a session's {@link SessionRef} ({@code agent-a/a-1}), so it never holds a {@code /}. Creating one
 * otherwise throws. For example, {@code agent-a}.
 */
public record ClientName(String value) implements MicroType<String> {
    public static final int MAX_LENGTH = 64;
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public ClientName {
        requireNonNull(value, "value");
        if (value.length() > MAX_LENGTH || !NAME.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "A client name is 1 to " + MAX_LENGTH + " lowercase letters, digits and hyphens: " + value);
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
