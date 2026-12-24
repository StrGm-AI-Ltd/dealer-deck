package com.strgmai.deck.stub;

import com.strgmai.deck.config.DeckKeyChecks;
import org.junit.jupiter.api.Test;

/** The stub's key comes from its deployment: its application.yml has none (#413). */
class DeckStubKeyTest {
    @Test
    void withoutItsKeyTheServerDoesntStart() {
        DeckKeyChecks.withoutItsKeyTheServerDoesntStart("DECK_STUB_KEY");
    }

    @Test
    void theDemoHasTheQuickStartsKey() {
        DeckKeyChecks.theDemoHasTheQuickStartsKey(
                "deck-stub",
                "demo-deck-stub-key-published-in-this-repository"
        );
    }
}
