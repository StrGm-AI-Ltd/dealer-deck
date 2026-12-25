package com.strgmai.deck.local.service.capacity;

import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What choosing workers needs to know of one live instance, copied under the server's lock: its parts and state, whether
 * a new lease may use it ({@code free}) or it may be stopped to make room ({@code idle}), whether an operation is under
 * way on it, the lease it serves, when it was last used, and by whose session.
 */
record InstanceFacts(
        ModelInstanceId id,
        ModelProfileId profileId,
        List<ModelInstancePart> parts,
        ModelInstanceState state,
        boolean free,
        boolean idle,
        boolean operationUnderWay,
        @Nullable LeaseId leaseId,
        Instant lastUsedAt,
        @Nullable SessionRef lastSessionRef
) {
    /** Whether it's split over several workers, whose parts reach each other over the link (D409, D429). */
    boolean isSplit() {
        return parts.size() > 1;
    }

    InstanceFacts {
        parts = List.copyOf(parts);
    }

    /** The memory it takes on {@code workerId}: its part there, if it has one. */
    long memoryOn(final WorkerId workerId) {
        return parts.stream()
                .filter(part -> part.workerId().equals(workerId))
                .mapToLong(part -> part.memoryBytes().value())
                .sum();
    }

    /** Whether {@code sessionRef}'s lease was the last it served while running. */
    boolean wasLastUsedBy(final SessionRef sessionRef) {
        return sessionRef.equals(lastSessionRef);
    }
}
