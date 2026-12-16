package com.strgmai.deck.stub;

import com.strgmai.deck.ServiceLayerRule;
import org.junit.jupiter.api.Test;

/** In the stub DECK server, the services use ports, not the adapters in the client packages. */
class ServiceLayerTest {
    @Test
    void theServicesDontDependOnTheAdapters() {
        ServiceLayerRule.checkMainClassesIn("com.strgmai.deck.stub");
    }
}
