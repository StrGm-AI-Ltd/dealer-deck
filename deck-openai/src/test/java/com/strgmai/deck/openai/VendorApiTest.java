package com.strgmai.deck.openai;

import com.strgmai.deck.VendorApiRule;
import org.junit.jupiter.api.Test;

/** In the EXTERNAL DECK server, only the client packages use a vendor's API (D405). */
class VendorApiTest {
    @Test
    void onlyTheClientPackagesUseAVendorsApi() {
        VendorApiRule.checkMainClassesIn("com.strgmai.deck.openai");
    }
}
