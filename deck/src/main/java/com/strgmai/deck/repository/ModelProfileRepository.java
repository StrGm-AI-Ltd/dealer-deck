package com.strgmai.deck.repository;

import com.strgmai.deck.model.ModelProfile;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The server's model profiles, which the deployment's own migrations insert. A profile is on offer while it's active,
 * its definition is neither disabled nor below a disabled one, and it has a price in force: the one that started last.
 */
public interface ModelProfileRepository {
    /** The profiles on offer at {@code at}, by name. */
    List<ModelProfile> profilesOnOffer(Instant at);

    /** Profile {@code profileId}, if it's on offer at {@code at}. */
    Optional<ModelProfile> profileOnOffer(
            ModelProfileId profileId,
            Instant at
    );
}
