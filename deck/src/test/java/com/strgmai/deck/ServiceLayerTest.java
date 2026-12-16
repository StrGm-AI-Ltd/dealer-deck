package com.strgmai.deck;

import org.junit.jupiter.api.Test;

/** In DECK's shared services, the services use ports, not the adapters in the client packages. */
class ServiceLayerTest {
    @Test
    void theServicesDontDependOnTheAdapters() {
        ServiceLayerRule.checkMainClassesIn("com.strgmai.deck");
    }
}
