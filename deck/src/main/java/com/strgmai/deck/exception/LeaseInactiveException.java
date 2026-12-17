package com.strgmai.deck.exception;

import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.types.LeaseId;

/** A chat request names a lease that was released or evicted. */
public class LeaseInactiveException extends RuntimeException {
    public LeaseInactiveException(final LeaseId leaseId, final LeaseState state) {
        super("Lease %s is %s".formatted(leaseId, state.getValue()));
    }
}
