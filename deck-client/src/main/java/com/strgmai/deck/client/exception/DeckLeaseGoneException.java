package com.strgmai.deck.client.exception;

/**
 * DECK no longer has the lease a call names: it ended it (a chat's {@code 409 lease_inactive}), or doesn't know it
 * ({@code 404}), e.g. after a restart.
 */
public class DeckLeaseGoneException extends DeckResponseException {
    public DeckLeaseGoneException(final int status, final String body) {
        super(status, body);
    }
}
