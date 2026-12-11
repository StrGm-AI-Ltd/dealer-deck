package com.strgmai.worker.exception;

/** A request to start an instance that this worker can't accept; {@code param} names the field. */
public class InvalidInstanceStartException extends RuntimeException {
    private final String param;

    public InvalidInstanceStartException(final String message, final String param) {
        super(message);
        this.param = param;
    }

    public String param() {
        return param;
    }
}
