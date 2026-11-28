package ai.strgm.deck.client.model;

import static org.assertj.core.api.Assertions.assertThat;

import ai.strgm.types.ModelName;
import ai.strgm.types.ProfileId;
import ai.strgm.types.TokenPrices;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeckProfileTest {
    private static final DeckProfile PROFILE = new DeckProfile(new ProfileId("nebius/large"), new ModelName("Qwen3-235B"), 32_768, TokenPrices.NONE,
            List.of(new ProfileId("nebius/small")));

    @Test
    void itFitsAContextUpToItsWindow() {
        assertThat(PROFILE.fitsContext(32_768)).isTrue();
        assertThat(PROFILE.fitsContext(32_767)).isTrue();
        assertThat(PROFILE.fitsContext(32_769)).isFalse();
    }

    @Test
    void itReducesOnlyTheProfilesItNames() {
        assertThat(PROFILE.reduces(new ProfileId("nebius/small"))).isTrue();
        assertThat(PROFILE.reduces(new ProfileId("nebius/other"))).isFalse();
    }
}
