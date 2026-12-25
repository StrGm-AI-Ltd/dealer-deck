package com.strgmai.worker.exception;

import com.strgmai.types.IpAddress;

/**
 * A part of a split, a helper or a main instance with helpers, while the worker's link is down (D429). The link coming
 * up ends this refusal, unlike the other refused starts. So worker.yaml gives it a code of its own, {@code link_down}.
 */
public class LinkDownException extends RuntimeException {
    public LinkDownException(final IpAddress linkAddress) {
        super(
                ("This worker's link address %s is on no interface that is up, "
                        + "so it takes no part in a split").formatted(linkAddress)
        );
    }
}
