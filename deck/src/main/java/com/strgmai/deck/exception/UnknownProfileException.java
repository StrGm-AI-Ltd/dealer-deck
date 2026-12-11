package com.strgmai.deck.exception;

import com.strgmai.types.ProfileId;

/** This DECK server offers no such profile. */
public class UnknownProfileException extends RuntimeException {
    public UnknownProfileException(final ProfileId profileId) {
        super("Unknown profile: " + profileId);
    }
}
