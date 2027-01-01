package com.strgmai.deck.client.exception;

/**
 * A DECK server answered outside its contract, deck.yaml. It answered with no body, a body that doesn't parse, or a
 * value that the document doesn't allow. An example is a lease state that a newer DECK adds. Or its answer isn't HTTP.
 */
public class DeckContractException extends RuntimeException {
    public DeckContractException(final String baseUrl, final String breach) {
        super("DECK server at %s answered outside deck.yaml: %s".formatted(baseUrl, breach));
    }

    public DeckContractException(final String baseUrl, final Throwable cause) {
        super("DECK server at " + baseUrl + " answered outside deck.yaml", cause);
    }
}
