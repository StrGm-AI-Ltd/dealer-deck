package com.strgmai.deck.local.model;

import static com.strgmai.deck.model.ServerType.EXTERNAL;
import static com.strgmai.deck.model.ServerType.LOCAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.DeckSettings;
import java.net.URI;
import java.util.Currency;
import org.junit.jupiter.api.Test;

/** A LOCAL server runs only on LOCAL settings that name no provider (#414). */
class LocalSettingsTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final URI NEBIUS_URL = URI.create("https://api.tokenfactory.nebius.com/v1/");

    @Test
    void localSettingsWithoutAProviderAreALocalServers() {
        final var settings = new DeckSettings(LOCAL, USD, null, null, null, null, null);

        assertThat(LocalSettings.of(settings)).isEqualTo(new LocalSettings(USD));
    }

    @Test
    void anExternalServersSettingsStopTheServer() {
        final var settings = new DeckSettings(EXTERNAL, USD, null, null, null, "nebius", NEBIUS_URL);

        assertThatThrownBy(() -> LocalSettings.of(settings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("its settings must say LOCAL, not EXTERNAL");
    }

    /** D396 let a LOCAL server front a model server, with a provider in its settings: that's deck-openai's, not this one's. */
    @Test
    void localSettingsWithAProviderOrItsAddressStopTheServer() {
        final var withProvider = new DeckSettings(LOCAL, USD, null, null, null, "omlx", null);
        final var withAddress = new DeckSettings(LOCAL, USD, null, null, null, null, NEBIUS_URL);

        assertThatThrownBy(() -> LocalSettings.of(withProvider))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("its settings name no provider");
        assertThatThrownBy(() -> LocalSettings.of(withAddress))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("its settings name no provider");
    }
}
