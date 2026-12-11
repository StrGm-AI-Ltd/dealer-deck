package ai.strgm.deck.stub;

import ai.strgm.deck.DatabaseAccessRule;
import org.junit.jupiter.api.Test;

/** In the stub, as in every DECK module, only the repositories use jOOQ: its server reads the database through them. */
class DatabaseAccessTest {
    @Test
    void onlyTheRepositoriesUseJooq() {
        DatabaseAccessRule.checkMainClassesIn("ai.strgm.deck.stub");
    }
}
