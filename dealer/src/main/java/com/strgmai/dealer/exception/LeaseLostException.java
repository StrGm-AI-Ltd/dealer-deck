package com.strgmai.dealer.exception;

import com.strgmai.types.LeaseId;
import com.strgmai.types.ServerName;

/** A DECK server no longer has a lease DEALER placed a request on: it ended it, or lost it in a restart (#118). */
public class LeaseLostException extends RuntimeException {
    /** The server reports the lease as ended. */
    public LeaseLostException(final ServerName serverName, final LeaseId leaseId) {
        super(message(serverName, leaseId));
    }

    /** {@code cause}: the client's exception for the server's answer, e.g. a 404 for a lease it doesn't know. */
    public LeaseLostException(
            final ServerName serverName,
            final LeaseId leaseId,
            final Throwable cause
    ) {
        super(message(serverName, leaseId), cause);
    }

    private static String message(final ServerName serverName, final LeaseId leaseId) {
        return "DECK server %s no longer has lease %s".formatted(serverName, leaseId);
    }
}
