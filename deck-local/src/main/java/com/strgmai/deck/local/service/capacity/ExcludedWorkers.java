package com.strgmai.deck.local.service.capacity;

import com.strgmai.deck.model.WorkerId;
import java.util.HashSet;
import java.util.Set;

/**
 * The workers that a lease's next placement leaves out, once they couldn't take its instance (D411). A worker that fell
 * short of memory, or gave no reading, is left out of every part. So is one whose link was down for a split's part
 * (D429). A worker whose report no longer has the model's files is left out of the MAIN part only. It may still take a
 * HELPER part, because a helper gets its share over the link (D419, D421). Each worker tried joins one set or the
 * other, so a lease's placements end.
 */
public record ExcludedWorkers(Set<WorkerId> fromEveryPart, Set<WorkerId> fromMainPart) {
    /** None left out: a lease's first placement. */
    public static final ExcludedWorkers NONE = new ExcludedWorkers(Set.of(), Set.of());

    public ExcludedWorkers {
        fromEveryPart = Set.copyOf(fromEveryPart);
        fromMainPart = Set.copyOf(fromMainPart);
    }

    /** These, and {@code workerId} out of every part. */
    public ExcludedWorkers withEveryPartOf(final WorkerId workerId) {
        return new ExcludedWorkers(with(fromEveryPart, workerId), fromMainPart);
    }

    /** These, and {@code workerId} out of the MAIN part. */
    public ExcludedWorkers withMainPartOf(final WorkerId workerId) {
        return new ExcludedWorkers(fromEveryPart, with(fromMainPart, workerId));
    }

    /** Whether {@code workerId} may take some part. */
    boolean mayTakeAPart(final WorkerId workerId) {
        return !fromEveryPart.contains(workerId);
    }

    /** Whether {@code workerId} may take the MAIN part, which a one-worker instance's one part is. */
    boolean mayTakeTheMainPart(final WorkerId workerId) {
        return mayTakeAPart(workerId) && !fromMainPart.contains(workerId);
    }

    private static Set<WorkerId> with(final Set<WorkerId> workerIds, final WorkerId workerId) {
        final Set<WorkerId> withWorker = new HashSet<>(workerIds);
        withWorker.add(workerId);
        return withWorker;
    }
}
