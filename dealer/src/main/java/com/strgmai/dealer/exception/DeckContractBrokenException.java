package com.strgmai.dealer.exception;

/**
 * A DECK server answered outside its contract, deck.yaml (#211). It answered with no body, a body that doesn't parse,
 * or a value that the document doesn't allow. Or its answer isn't HTTP.
 */
public class DeckContractBrokenException extends RuntimeException {
    public DeckContractBrokenException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
