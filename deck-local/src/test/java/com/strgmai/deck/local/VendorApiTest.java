package com.strgmai.deck.local;

import com.strgmai.deck.VendorApiRule;
import org.junit.jupiter.api.Test;

/** In the LOCAL DECK server, only the client packages use a vendor's API (D405). */
class VendorApiTest {
    @Test
    void onlyTheClientPackagesUseAVendorsApi() {
        VendorApiRule.checkMainClassesIn("com.strgmai.deck.local");
    }
}
