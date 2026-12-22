package com.strgmai.deck.client.exception;

/**
 * DECK no longer has the lease that a call names. Either DECK ended the lease (a chat's {@code 409 lease_inactive}), or
 * DECK doesn't know it ({@code 404}), for example after a restart.
 */
public class DeckLeaseGoneException extends DeckResponseException {
    public DeckLeaseGoneException(final int status, final String body) {
        super(status, body);
    }
}
