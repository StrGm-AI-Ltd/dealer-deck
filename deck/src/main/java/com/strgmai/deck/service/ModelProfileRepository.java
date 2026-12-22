package com.strgmai.deck.service;

import com.strgmai.deck.model.ModelProfile;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The server's model profiles, which the deployment's own migrations insert. A profile is on offer while it's active,
 * and while its definition is neither disabled nor below a disabled one. The profile also needs a price in force: the
 * price that started last.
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
