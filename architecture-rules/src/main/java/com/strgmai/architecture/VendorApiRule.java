package com.strgmai.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;

/**
 * No vendor's API at the core (D405). Each API's adapter lives in a client package, and only the client packages use a
 * vendor API's client. Today, the only vendor API client is our client of OpenAI's chat API. A native provider's SDK
 * (D89) or another engine's client adds its packages here, with its adapter.
 */
public final class VendorApiRule {
    private static final String[] VENDOR_API_PACKAGES = {"com.strgmai.openai.."};
    private static final ArchRule ONLY_CLIENTS_USE_VENDOR_APIS = noClasses()
            .that()
            .resideOutsideOfPackage("com.strgmai..client..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(VENDOR_API_PACKAGES)
            .allowEmptyShould(true)
            .as("only the client packages use a vendor's API");

    private VendorApiRule() {}

    public static ArchRule rule() {
        return ONLY_CLIENTS_USE_VENDOR_APIS;
    }
}
