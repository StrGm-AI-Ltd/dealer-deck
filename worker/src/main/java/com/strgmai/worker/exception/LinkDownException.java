package com.strgmai.worker.exception;

import com.strgmai.types.IpAddress;

/**
 * A part of a split, a helper or a main instance with helpers, while the worker's link is down (D429). The link coming
 * up ends this refusal, unlike the other refused starts. So worker.yaml gives it a code of its own, {@code link_down}.
 */
public class LinkDownException extends RuntimeException {
    public LinkDownException(final IpAddress linkAddress) {
        super("This worker's link address %s %s, so it takes no part in a split".formatted(
                linkAddress,
                whyDown(linkAddress)
        ));
    }

    /**
     * Why {@code linkAddress} counts as down, in the words an operator fixes it by (D429). A loopback address, the
     * host's address for itself, needs the setting changed. Any other address needs its interface up.
     */
    public static String whyDown(final IpAddress linkAddress) {
        return linkAddress.isLoopback()
                ? "is a loopback address, which no other board can reach (set worker.link.address, "
                        + "WORKER_LINK_ADDRESS, to the board's address on the link)"
                : "is on no interface that is up";
    }
}
