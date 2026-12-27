package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * The session that a DECK lease is for. DECK treats the value as opaque, and DEALER sends
 * {@code <client>/<session id>}. For example, {@code agent-a/a-1}. DEALER escapes any {@code %} and {@code /} in the
 * client's name, so the first {@code /} always ends it (#566).
 */
public record SessionRef(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public SessionRef {
        requireNonNull(value, "value");
    }

    /**
     * The reference DEALER sends for a client's session. The client's name has {@code %} written as {@code %25} and
     * {@code /} as {@code %2F}. So client {@code team} with session {@code a/1}, and client {@code team/a} with session
     * {@code 1}, get two references. A name with neither keeps its plain form.
     */
    public static SessionRef of(final ClientName clientName, final SessionId sessionId) {
        final var escapedClientName = clientName.value()
                .replace("%", "%25")
                .replace("/", "%2F");
        return new SessionRef(escapedClientName + "/" + sessionId.value());
    }

    @Override
    public String toString() {
        return value;
    }
}
