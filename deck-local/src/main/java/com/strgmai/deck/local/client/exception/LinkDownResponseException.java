package com.strgmai.deck.local.client.exception;

/**
 * The worker's program refused a part of a split because its link is down ({@code 409}, code {@code link_down}, D429).
 * The worker's state conflicts, not the request, and the refusal ends once the link is up.
 */
public class LinkDownResponseException extends WorkerResponseException {
    // TODO(#447): a type of its own for the reason
    private final String reason;

    public LinkDownResponseException(
            final int status,
            final String body,
            final String reason
    ) {
        super(status, body);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
