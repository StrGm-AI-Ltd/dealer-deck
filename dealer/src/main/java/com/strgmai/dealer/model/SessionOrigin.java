package com.strgmai.dealer.model;

/** Who named a session: the client, with {@code X-Session-Id}, or DEALER, for a request without one (D435). */
public enum SessionOrigin {
    /** The client named the session with {@code X-Session-Id}. */
    CLIENT,
    /**
     * DEALER opened the session for a request without {@code X-Session-Id}, with an id of its own. DEALER doesn't know
     * the conversation's history, so the session stays inside (D384).
     */
    DEALER;

    /** Whether a session of this origin may run on an external server, when its client allows that. */
    public boolean mayRunOutside() {
        return switch (this) {
            case CLIENT -> true;
            case DEALER -> false;
        };
    }
}
