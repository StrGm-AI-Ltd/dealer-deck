package com.strgmai.deck.local;

import com.strgmai.deck.ServiceLayerRule;
import org.junit.jupiter.api.Test;

/** In the LOCAL DECK server, the services use ports, not the adapters in the client packages. */
class ServiceLayerTest {
    @Test
    void theServicesDontDependOnTheAdapters() {
        ServiceLayerRule.checkMainClassesIn("com.strgmai.deck.local");
    }
}
