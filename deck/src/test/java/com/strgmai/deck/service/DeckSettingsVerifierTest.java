package com.strgmai.deck.service;

import static com.strgmai.deck.model.ServerType.LOCAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.strgmai.deck.exception.MissingDeckSettingsException;
import com.strgmai.deck.model.DeckSettings;
import com.strgmai.deck.repository.DeckSettingsRepository;
import java.util.Currency;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

class DeckSettingsVerifierTest {
    private static final DeckSettings LOCAL_SETTINGS =
            new DeckSettings(LOCAL, Currency.getInstance("USD"), null, null, null, null, null);

    private final DeckSettingsRepository repository = mock(DeckSettingsRepository.class);
    private final DeckSettingsVerifier verifier = new DeckSettingsVerifier(repository);

    @Test
    void aServerWithSettingsStarts() {
        when(repository.settings()).thenReturn(Optional.of(LOCAL_SETTINGS));

        verifier.run(new DefaultApplicationArguments());

        assertThat(verifier.requiredSettings()).isEqualTo(LOCAL_SETTINGS);
    }

    @Test
    void aServerWithoutSettingsStopsAndSaysHowToAddThem() {
        when(repository.settings()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> verifier.run(new DefaultApplicationArguments()))
                .isInstanceOf(MissingDeckSettingsException.class)
                .hasMessageContaining("deployment migration")
                .hasMessageContaining("DECK_DEPLOYMENTMIGRATIONS_LOCATIONS");
    }
}
