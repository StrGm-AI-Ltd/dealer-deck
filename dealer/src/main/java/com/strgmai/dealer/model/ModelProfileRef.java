package com.strgmai.dealer.model;

import com.strgmai.deck.client.model.DeckProfile;

/** A profile on a DECK server: what a request is placed on. */
public record ModelProfileRef(DeckServerRef serverRef, DeckProfile profile) {
    public String key() {
        return "%s/%s".formatted(serverRef.name(), profile.id());
    }

    public boolean external() {
        return serverRef.external();
    }
}
