package com.strgmai.deck.model;

import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.util.Comparator.comparing;
import static java.util.Comparator.reverseOrder;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One running copy of a profile's model, on one worker or split across several, as DECK records it.
 *
 * @param address where its main part answers, once it's running
 * @param lastUsedAt when a lease last used it: the instance unused longest is stopped first
 * @param parts its part on each of its workers, which never change. Whatever order the parts are given in, the MAIN
 *        part comes first, then the helpers, the largest share first
 */
public record ModelInstance(
        ModelInstanceId id,
        ModelProfileId profileId,
        ModelInstanceState state,
        @Nullable InferenceServerAddress address,
        Instant createdAt,
        @Nullable Instant lastUsedAt,
        @Nullable Instant stoppedAt,
        List<ModelInstancePart> parts
) {
    /**
     * The MAIN part first (false sorts before true), then the largest share, then the worker's id, so ties keep one
     * order.
     */
    private static final Comparator<ModelInstancePart> MAIN_PART_FIRST = comparing(
            (ModelInstancePart part) -> part.role() != MAIN
    )
            .thenComparing(part -> part.share().value(), reverseOrder())
            .thenComparing(part -> part.workerId().value());

    public ModelInstance {
        parts = parts.stream()
                .sorted(MAIN_PART_FIRST)
                .toList();
    }
}
