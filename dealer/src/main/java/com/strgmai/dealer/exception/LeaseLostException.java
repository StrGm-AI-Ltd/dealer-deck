package com.strgmai.dealer.exception;

import com.strgmai.types.LeaseId;
import com.strgmai.types.ServerName;

/**
 * A DECK server no longer has a lease that DEALER placed a request on (#118). The server ended the lease, or lost it in
 * a restart.
 */
public class LeaseLostException extends RuntimeException {
    /** The server reports the lease as ended. */
    public LeaseLostException(final ServerName serverName, final LeaseId leaseId) {
        super(message(serverName, leaseId));
    }

    /**
     * {@code cause}: the client's exception for the server's answer, for example a 404 for a lease that the server
     * doesn't know.
     */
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
