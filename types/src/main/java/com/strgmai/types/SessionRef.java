package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * The session that a DECK lease is for. DECK treats the value as opaque, and DEALER sends
 * {@code <client>/<session id>}. For example, {@code agent-a/a-1}. DEALER escapes any {@code %} and {@code /} in the
 * client's name, so the first {@code /} always ends the client's name (#566).
 */
public record SessionRef(String value) implements MicroType<String> {
    /** What ends the client's name in a reference. */
    private static final String SEPARATOR = "/";
    /** A {@code %} in a client's name, escaped. */
    private static final String ESCAPED_PERCENT = "%25";
    /** A {@link #SEPARATOR} in a client's name, escaped. */
    private static final String ESCAPED_SEPARATOR = "%2F";

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public SessionRef {
        requireNonNull(value, "value");
    }

    /**
     * The reference DEALER sends for a client's session. So client {@code team} with session {@code a/1}, and client
     * {@code team/a} with session {@code 1}, get two references.
     */
    public static SessionRef of(final ClientName clientName, final SessionId sessionId) {
        return new SessionRef(escaped(clientName) + SEPARATOR + sessionId.value());
    }

    /**
     * The client's name with {@code %} written as {@code %25}, then {@code /} as {@code %2F}. The {@code %} goes first,
     * so a name that holds {@code %2F} stays apart from one that holds {@code /}. Only these two are escaped, so every
     * other name keeps its plain reference, and the leases that DECK already holds still match.
     */
    private static String escaped(final ClientName clientName) {
        return clientName.value()
                .replace("%", ESCAPED_PERCENT)
                .replace(SEPARATOR, ESCAPED_SEPARATOR);
    }

    @Override
    public String toString() {
        return value;
    }
}
