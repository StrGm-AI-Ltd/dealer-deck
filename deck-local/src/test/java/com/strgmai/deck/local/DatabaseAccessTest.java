package com.strgmai.deck.local;

import com.strgmai.deck.DatabaseAccessRule;
import org.junit.jupiter.api.Test;

/** In the LOCAL server, as in every DECK module, only the repositories use jOOQ: its server reads the database through them. */
class DatabaseAccessTest {
    @Test
    void onlyTheRepositoriesUseJooq() {
        DatabaseAccessRule.checkMainClassesIn("com.strgmai.deck.local");
    }
}
