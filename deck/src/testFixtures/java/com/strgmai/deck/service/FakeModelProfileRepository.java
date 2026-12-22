package com.strgmai.deck.service;

import static java.util.Comparator.comparing;

import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An in-memory {@link ModelProfileRepository}, for the services' unit tests. It holds the profiles that a test offers,
 * by name, whatever the time. The rules for what puts a profile on offer belong to {@link JooqModelProfileRepository}
 * and its own tests. They cover the profile's state, its definition's state and its price in force. The fake is
 * thread-safe.
 */
public class FakeModelProfileRepository implements ModelProfileRepository {
    private final Map<ModelProfileId, ModelProfile> profilesById = new LinkedHashMap<>();

    /** Puts {@code profile} on offer. */
    public synchronized void offer(final ModelProfile profile) {
        profilesById.put(profile.id(), profile);
    }

    @Override
    public synchronized List<ModelProfile> profilesOnOffer(final Instant at) {
        return profilesById.values().stream()
                .sorted(comparing(profile -> profile.id().value()))
                .toList();
    }

    @Override
    public synchronized Optional<ModelProfile> profileOnOffer(
            final ModelProfileId profileId,
            final Instant at
    ) {
        return Optional.ofNullable(profilesById.get(profileId));
    }
}
