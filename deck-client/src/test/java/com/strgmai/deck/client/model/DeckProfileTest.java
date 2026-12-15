package com.strgmai.deck.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeckProfileTest {
    private static final DeckProfile PROFILE = new DeckProfile(
            new ModelProfileId("nebius/large"),
            new ModelName("Qwen3-235B"),
            32_768,
            TokenPrices.NONE,
            List.of(new ModelProfileId("nebius/small"))
    );

    @Test
    void itFitsAContextUpToItsWindow() {
        assertThat(PROFILE.fitsContext(32_768)).isTrue();
        assertThat(PROFILE.fitsContext(32_767)).isTrue();
        assertThat(PROFILE.fitsContext(32_769)).isFalse();
    }

    @Test
    void itReducesOnlyTheProfilesItNames() {
        assertThat(PROFILE.reduces(new ModelProfileId("nebius/small"))).isTrue();
        assertThat(PROFILE.reduces(new ModelProfileId("nebius/other"))).isFalse();
    }
}
