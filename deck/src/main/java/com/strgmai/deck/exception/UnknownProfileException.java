package com.strgmai.deck.exception;

import com.strgmai.types.ModelProfileId;

/** This DECK server offers no such profile. */
public class UnknownProfileException extends RuntimeException {
    public UnknownProfileException(final ModelProfileId profileId) {
        super("Unknown profile: " + profileId);
    }
}
