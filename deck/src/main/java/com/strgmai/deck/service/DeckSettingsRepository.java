package com.strgmai.deck.service;

import com.strgmai.deck.model.DeckSettings;
import java.util.Optional;

/** The server's settings: one row, which the deployment's own migrations insert. */
public interface DeckSettingsRepository {
    /** The server's settings, or nothing until the deployment's migrations have inserted them. */
    Optional<DeckSettings> settings();
}
