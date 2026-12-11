package ai.strgm.deck.service;

import ai.strgm.deck.exception.MissingDeckSettingsException;
import ai.strgm.deck.model.DeckSettings;
import ai.strgm.deck.repository.DeckSettingsRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** A DECK server runs only with its settings, which the deployment's own migrations insert: without them, it stops. */
@Component
public class DeckSettingsVerifier implements ApplicationRunner {
    private final DeckSettingsRepository deckSettingsRepository;

    public DeckSettingsVerifier(final DeckSettingsRepository deckSettingsRepository) {
        this.deckSettingsRepository = deckSettingsRepository;
    }

    @Override
    public void run(final ApplicationArguments arguments) {
        requiredSettings();
    }

    /** The server's settings; throws if it has none. */
    public DeckSettings requiredSettings() {
        return deckSettingsRepository.settings()
                .orElseThrow(MissingDeckSettingsException::new);
    }
}
