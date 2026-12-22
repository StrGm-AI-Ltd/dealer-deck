package com.strgmai.types;

import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * The session that a DECK lease is for. DECK treats the value as opaque, and DEALER sends
 * {@code <client>/<session id>}. For example, {@code agent-a/a-1}.
 */
public record SessionRef(String value) implements MicroType<String> {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public SessionRef {
        requireNonNull(value, "value");
    }

    /** The reference DEALER sends for a client's session. */
    public static SessionRef of(final ClientName clientName, final SessionId sessionId) {
        return new SessionRef(clientName.value() + "/" + sessionId.value());
    }

    @Override
    public String toString() {
        return value;
    }
}
