package com.strgmai.deck.local;

import com.strgmai.deck.config.DeckKeyChecks;
import org.junit.jupiter.api.Test;

/** The LOCAL server's key comes from its deployment: its application.yml has none (#413). */
class DeckLocalKeyTest {
    @Test
    void withoutItsKeyTheServerDoesntStart() {
        DeckKeyChecks.withoutItsKeyTheServerDoesntStart("DECK_LOCAL_KEY");
    }

    @Test
    void theDemoProfileHasTheQuickStartsKey() {
        DeckKeyChecks.theDemoProfileHasTheQuickStartsKey("deck-key-local");
    }
}
