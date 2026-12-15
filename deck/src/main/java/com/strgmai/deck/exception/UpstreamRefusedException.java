package com.strgmai.deck.exception;

import org.jspecify.annotations.Nullable;

/**
 * The upstream server, the server behind DECK that answers a chat (a provider, or a board's inference server), refused a
 * chat request. {@code upstreamErrorBody} is its error body, passed on unchanged, and blank when it sent none;
 * {@code retryAfter} is its {@code Retry-After}, if any.
 */
public class UpstreamRefusedException extends RuntimeException {
    /** What the upstream server's refusal means for the caller. */
    public enum Reason {
        /** Too many requests: retry later. */
        RATE_LIMITED,
        /** The forwarded credential was rejected. */
        CREDENTIAL_REJECTED,
        /** The request itself was rejected, e.g. an unknown model or invalid content. */
        REQUEST_REJECTED,
        /** Any other error. */
        UNAVAILABLE,
        /** The upstream server answered with an error whose body couldn't be read. */
        UNREADABLE
    }

    private final Reason reason;
    private final String upstreamErrorBody;
    private final @Nullable String retryAfter;

    public UpstreamRefusedException(
            final Reason reason,
            final String message,
            final String upstreamErrorBody,
            final @Nullable String retryAfter
    ) {
        this(reason, message, upstreamErrorBody, retryAfter, null);
    }

    /** {@code cause}: the client's failure it translates, which says why the error couldn't be read, if it couldn't. */
    public UpstreamRefusedException(
            final Reason reason,
            final String message,
            final String upstreamErrorBody,
            final @Nullable String retryAfter,
            final @Nullable Throwable cause
    ) {
        super(message, cause);
        this.reason = reason;
        this.upstreamErrorBody = upstreamErrorBody;
        this.retryAfter = retryAfter;
    }

    public Reason reason() {
        return reason;
    }

    public String upstreamErrorBody() {
        return upstreamErrorBody;
    }

    public @Nullable String retryAfter() {
        return retryAfter;
    }
}
