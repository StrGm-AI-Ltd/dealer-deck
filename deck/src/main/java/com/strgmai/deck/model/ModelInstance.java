package com.strgmai.deck.model;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ProfileId;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One running copy of a profile's model, on one worker or split across several, as DECK records it.
 *
 * @param address where its main part answers, once it's running
 * @param lastUsedAt when a lease last used it: the one unused longest is stopped first
 * @param parts its part on each of its workers, the MAIN part first, which never change
 */
public record ModelInstance(
        ModelInstanceId id,
        ProfileId profileId,
        ModelInstanceState state,
        @Nullable InferenceServerAddress address,
        Instant createdAt,
        @Nullable Instant lastUsedAt,
        @Nullable Instant stoppedAt,
        List<ModelInstancePart> parts
) {
    public ModelInstance {
        parts = List.copyOf(parts);
    }
}
