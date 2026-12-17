package com.strgmai.deck.local.client.exception;

/**
 * A worker's program answered outside its contract (worker.yaml): with no body, a body that doesn't parse, or a value
 * the document doesn't allow, such as a state a newer program adds.
 */
public class WorkerContractException extends RuntimeException {
    public WorkerContractException(final String baseUrl, final String what) {
        super("Worker program at %s answered outside its contract: %s".formatted(baseUrl, what));
    }

    public WorkerContractException(final String baseUrl, final Throwable cause) {
        super("Worker program at " + baseUrl + " answered outside its contract", cause);
    }
}
