package com.strgmai.dealer.exception;

/**
 * A DECK server answered outside its contract, deck.yaml (#211). Its answer had no body, a body that doesn't parse,
 * or a value that the document doesn't allow.
 */
public class DeckContractBrokenException extends RuntimeException {
    public DeckContractBrokenException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
