package com.strgmai.deck.exception;

import com.strgmai.types.LeaseId;
import java.util.List;

/** A profile has no capacity for another lease; {@code blockers} are the active leases that block the new lease. */
public class LeaseConflictException extends RuntimeException {
    private final List<LeaseId> blockers;

    public LeaseConflictException(final String message, final List<LeaseId> blockers) {
        super(message);
        this.blockers = blockers;
    }

    public List<LeaseId> blockers() {
        return blockers;
    }
}
