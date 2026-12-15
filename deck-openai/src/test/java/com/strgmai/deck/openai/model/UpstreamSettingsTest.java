package com.strgmai.deck.openai.model;

import static com.strgmai.deck.model.ServerType.EXTERNAL;
import static com.strgmai.deck.model.ServerType.LOCAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.DeckSettings;
import java.net.URI;
import java.util.Currency;
import org.junit.jupiter.api.Test;

/** An OpenAI-compatible DECK server's upstream comes from its settings, which must name one. */
class UpstreamSettingsTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final URI NEBIUS_URL = URI.create("https://api.tokenfactory.nebius.com/v1/");
    private static final URI OMLX_URL = URI.create("http://127.0.0.1:9191/v1/");

    @Test
    void anExternalServersUpstreamIsItsProvider() {
        final var settings = new DeckSettings(
                EXTERNAL,
                USD,
                null,
                null,
                null,
                "nebius",
                NEBIUS_URL
        );

        assertThat(UpstreamSettings.of(settings))
                .isEqualTo(new UpstreamSettings(EXTERNAL, "nebius", NEBIUS_URL));
    }

    /** D396: until the local DECK server (#160), a LOCAL server may front a model server on the operator's machines. */
    @Test
    void aLocalServersUpstreamIsTheModelServerItFronts() {
        final var settings = new DeckSettings(LOCAL, USD, null, null, null, "omlx", OMLX_URL);

        assertThat(UpstreamSettings.of(settings))
                .isEqualTo(new UpstreamSettings(LOCAL, "omlx", OMLX_URL));
    }

    @Test
    void settingsWithoutAProviderOrItsAddressStopTheServer() {
        final var withoutProvider = new DeckSettings(LOCAL, USD, null, null, null, null, null);
        final var withoutAddress = new DeckSettings(LOCAL, USD, null, null, null, "omlx", null);

        assertThatThrownBy(() -> UpstreamSettings.of(withoutProvider))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Set upstream_provider and upstream_base_url in deck_settings");
        assertThatThrownBy(() -> UpstreamSettings.of(withoutAddress))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Set upstream_provider and upstream_base_url in deck_settings");
    }
}
