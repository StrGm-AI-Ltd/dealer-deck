package com.strgmai.deck;

import org.junit.jupiter.api.Test;

/** In the shared DECK module, only the client packages use a vendor's API (D405). */
class VendorApiTest {
    @Test
    void onlyTheClientPackagesUseAVendorsApi() {
        VendorApiRule.checkMainClassesIn("com.strgmai.deck");
    }
}
