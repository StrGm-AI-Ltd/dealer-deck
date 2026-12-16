package com.strgmai.deck;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

/**
 * DECK's services reach the outside world through ports they own, never through an adapter: in a DECK module, no class
 * in a service package depends on a class in a client package, where the adapters live, except the domain types a
 * client keeps in its model package (the code conventions' §15.11 and §15.15). Each module's {@code ServiceLayerTest}
 * checks it against its own main classes, as {@link VendorApiRule} does for vendors' APIs.
 */
public final class ServiceLayerRule {
    private static final ArchRule SERVICES_USE_PORTS_NOT_ADAPTERS = noClasses()
            .that()
            .resideInAPackage("com.strgmai.deck..service..")
            .should()
            .dependOnClassesThat(
                    resideInAPackage("com.strgmai.deck..client..")
                            .and(not(resideInAPackage("com.strgmai.deck..client.model..")))
            );

    private ServiceLayerRule() {}

    /** Fails if a service class in {@code packageName}, or below it, depends on an adapter in a client package. */
    public static void checkMainClassesIn(final String packageName) {
        final var mainClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(packageName);

        SERVICES_USE_PORTS_NOT_ADAPTERS.check(mainClasses);
    }
}
