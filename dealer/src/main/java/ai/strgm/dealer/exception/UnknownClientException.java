package ai.strgm.dealer.exception;

import ai.strgm.types.ClientName;

/** No client has this name. */
public class UnknownClientException extends RuntimeException {
    public UnknownClientException(final ClientName name) {
        super("Unknown client: " + name);
    }
}
