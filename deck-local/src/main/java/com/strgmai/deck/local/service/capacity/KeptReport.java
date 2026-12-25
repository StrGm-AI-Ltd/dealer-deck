package com.strgmai.deck.local.service.capacity;

import static com.strgmai.worker.api.model.LinkState.DOWN;

import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.model.Engine;
import com.strgmai.worker.api.model.LinkState;
import java.time.Instant;
import java.util.Set;

/**
 * What DECK keeps of a worker's last reading that worked. That's when it was taken, the engines its program runs
 * (D421), its link's state (D429) and its models' files (D419). It's kept and dropped as one, so the offer counts the
 * worker for the report retention after that reading.
 */
record KeptReport(
        Instant reportedAt,
        Set<Engine> engines,
        LinkState linkState,
        WorkerModelFiles modelFiles
) {
    KeptReport {
        engines = Set.copyOf(engines);
    }

    /** This report, with the link down: the worker answered so after the reading was taken (D429). */
    KeptReport withLinkDown() {
        return new KeptReport(reportedAt, engines, DOWN, modelFiles);
    }
}
