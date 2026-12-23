package com.strgmai.deck.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.ServerName;
import org.junit.jupiter.api.Test;

/** A DECK server's key: a blank one stops the server at startup (#413). */
class DeckPropertiesTest {
    private static final ServerName SERVER_NAME = new ServerName("stub");

    /** A request with an empty bearer key would match a blank key. */
    @Test
    void aBlankKeyIsRefused() {
        assertThatThrownBy(() -> new DeckProperties(SERVER_NAME, " ", 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("deck.api-key must not be blank");
        assertThat(new DeckProperties(SERVER_NAME, "deck-key", 30).apiKey()).isEqualTo("deck-key");
    }
}
