package com.strgmai.deck.local;

import com.strgmai.deck.config.DeckKeyChecks;
import org.junit.jupiter.api.Test;

/** The LOCAL server's key comes from its deployment: its application.yml has none, and no demo runs it (#413). */
class DeckLocalKeyTest {
    @Test
    void withoutItsKeyTheServerDoesntStart() {
        DeckKeyChecks.withoutItsKeyTheServerDoesntStart("DECK_LOCAL_KEY");
    }
}
