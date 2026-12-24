package com.strgmai.deck.openai;

import com.strgmai.deck.config.DeckKeyChecks;
import org.junit.jupiter.api.Test;

/** The OpenAI-compatible server's key comes from its deployment: its application.yml has none (#413). */
class DeckOpenAiKeyTest {
    @Test
    void withoutItsKeyTheServerDoesntStart() {
        DeckKeyChecks.withoutItsKeyTheServerDoesntStart("DECK_NEBIUS_KEY");
    }

    @Test
    void theDemoHasTheQuickStartsKey() {
        DeckKeyChecks.theDemoHasTheQuickStartsKey(
                "deck-openai",
                "demo-deck-nebius-key-published-in-this-repository"
        );
    }
}
