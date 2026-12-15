package com.strgmai.deck;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

/**
 * DECK's core never depends on a vendor's API (D405): in every DECK module, only the client packages, where each API's
 * adapter lives, use the client of OpenAI's chat API. Each module's {@code VendorApiTest} checks it against its own main
 * classes, as {@link DatabaseAccessRule} does for jOOQ.
 */
public final class VendorApiRule {
    /**
     * The packages of every vendor API's client DECK uses: our client of OpenAI's chat API today. A native provider's
     * SDK (D89), or another engine's client, adds its packages here with its adapter.
     */
    private static final String[] VENDOR_API_PACKAGES = {"com.strgmai.openai.."};
    private static final ArchRule ONLY_CLIENTS_USE_VENDOR_APIS = noClasses()
            .that()
            .resideOutsideOfPackage("com.strgmai.deck..client..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(VENDOR_API_PACKAGES);

    private VendorApiRule() {}

    /** Fails if a main class in {@code packageName}, or below it, uses a vendor's API outside a client package. */
    public static void checkMainClassesIn(final String packageName) {
        final var mainClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(packageName);

        ONLY_CLIENTS_USE_VENDOR_APIS.check(mainClasses);
    }
}
