package com.strgmai.deck.service;

import com.strgmai.deck.model.LeaseAcquisition;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One DECK interface, with two implementations (D105). Each implementation is an application of its own. The
 * {@code deck-openai} module is backed by an OpenAI-compatible provider, such as Nebius Token Factory or a local oMLX
 * server. The {@code deck-stub} module simulates local hardware. {@link AbstractDeckServer} holds what the
 * implementations share.
 */
public interface DeckServer {
    OfferedProfiles modelProfiles();

    /**
     * Acquires a lease on {@code profileId} for {@code sessionRef}, idempotently. If the session already holds an
     * active lease on the profile, that lease is returned unchanged ({@code created} is false).
     */
    LeaseAcquisition acquireLease(ModelProfileId profileId, SessionRef sessionRef);

    LeaseSnapshot lease(LeaseId leaseId);

    /** The active leases, oldest first; only those on {@code profileId} and of {@code sessionRef}, if given. */
    List<LeaseSnapshot> leases(@Nullable ModelProfileId profileId, @Nullable SessionRef sessionRef);

    void releaseLease(LeaseId leaseId);

    LeaseSnapshot evictLease(LeaseId leaseId);

    ServerState state();

    /**
     * Opens the completion on lease {@code leaseId}, with the provider credential to forward, if the server needs one.
     * Throws before streaming starts if the lease isn't active or the provider refuses the request.
     */
    ChatStream openChatStream(
            LeaseId leaseId,
            @Nullable String providerAuthorization,
            ChatRequest chatRequest
    );
}
