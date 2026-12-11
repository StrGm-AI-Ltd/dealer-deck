package com.strgmai.deck.exception;

import com.strgmai.types.LeaseId;

/** This DECK server never granted such a lease. */
public class UnknownLeaseException extends RuntimeException {
    public UnknownLeaseException(final LeaseId leaseId) {
        super("Unknown lease: " + leaseId);
    }
}
