package ai.strgm.dealer.exception;

import ai.strgm.types.ClientName;

/** A client with this name exists already, active or disabled. */
public class ClientNameTakenException extends RuntimeException {
    public ClientNameTakenException(final ClientName name) {
        super("A client named " + name + " exists already");
    }
}
