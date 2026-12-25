package com.strgmai.deck.local.service.capacity;

import static com.strgmai.worker.api.model.LinkState.DOWN;

import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.model.Engine;
import com.strgmai.worker.api.model.LinkState;
import java.time.Instant;
import java.util.Set;

/**
 * What DECK keeps of a worker's last reading that worked. That's when DECK asked for it, the engines its program runs
 * (D421), its link's state (D429) and its models' files (D419). It's kept and dropped as one, so the offer counts the
 * worker for the report retention after that reading. The link's state comes from the reading, or from a later
 * {@code link_down} answer, and {@code linkStateAt} is when DECK asked for the newer of the two.
 */
record KeptReport(
        Instant reportedAt,
        Set<Engine> engines,
        LinkState linkState,
        Instant linkStateAt,
        WorkerModelFiles modelFiles
) {
    KeptReport {
        engines = Set.copyOf(engines);
    }

    /** This report, with the link down: the worker answered so to a start that DECK sent at {@code askedAt} (D429). */
    KeptReport withLinkDown(final Instant askedAt) {
        return new KeptReport(reportedAt, engines, DOWN, askedAt, modelFiles);
    }
}
