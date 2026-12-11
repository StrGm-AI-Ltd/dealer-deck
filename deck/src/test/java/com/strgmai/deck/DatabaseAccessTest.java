package com.strgmai.deck;

import org.junit.jupiter.api.Test;

/** In the shared DECK module, only the repositories, and jOOQ's generated classes, use jOOQ. */
class DatabaseAccessTest {
    @Test
    void onlyTheRepositoriesUseJooq() {
        DatabaseAccessRule.checkMainClassesIn("com.strgmai.deck");
    }
}
