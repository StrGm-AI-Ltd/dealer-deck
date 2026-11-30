package ai.strgm.dealer.model;

import ai.strgm.dealer.api.model.ClientState;
import java.time.Instant;

/**
 * A client as DEALER keeps it: the client, whether its key gets in ({@code state}), and when it was created and last
 * changed, its key included. Its API key isn't part of it.
 */
public record ManagedClient(Client client, ClientState state, Instant createdAt, Instant updatedAt) {

    /** Whether the client's key gets in. */
    public boolean active() {
        return state == ClientState.ACTIVE;
    }
}
