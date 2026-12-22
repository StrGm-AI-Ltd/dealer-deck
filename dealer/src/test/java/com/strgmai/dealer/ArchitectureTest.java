package com.strgmai.dealer;

import static com.tngtech.archunit.library.freeze.FreezingArchRule.freeze;

import com.strgmai.architecture.CoreIsolationRule;
import com.strgmai.architecture.DatabaseAccessRule;
import com.strgmai.architecture.DomainModelRule;
import com.strgmai.architecture.GeneratedApiRule;
import com.strgmai.architecture.LayerRule;
import com.strgmai.architecture.MainClasses;
import com.strgmai.architecture.PackageCycleRule;
import com.strgmai.architecture.VendorApiRule;
import com.tngtech.archunit.core.domain.JavaClasses;
import org.junit.jupiter.api.Test;

/** DEALER follows the hexagonal architecture (the code conventions' §15.26), checked against its own main classes. */
class ArchitectureTest {
    private static final String ROOT_PACKAGE = "com.strgmai.dealer";
    private static final JavaClasses MAIN_CLASSES = MainClasses.in(ROOT_PACKAGE);

    // the violations already known are frozen in src/test/archunit_store: a new violation fails the build
    // TODO(#436): DEALER's services use DeckRegistry and deck-client's stream directly, not ports
    // TODO(#62): DEALER's domain model holds the configuration's records
    @Test
    void dependenciesPointInwards() {
        freeze(LayerRule.rule(ROOT_PACKAGE)).check(MAIN_CLASSES);
    }

    // the violations already known are frozen in src/test/archunit_store: a new violation fails the build
    // TODO(#62): Session, DealerSnapshot and DeckServerRef hold the configuration's records
    @Test
    void theDomainModelIsPlainJava() {
        freeze(DomainModelRule.rule()).check(MAIN_CLASSES);
    }

    @Test
    void generatedApiCodeStaysAtTheEdges() {
        GeneratedApiRule.rule().check(MAIN_CLASSES);
    }

    @Test
    void noCyclesBetweenPackages() {
        PackageCycleRule.rule(ROOT_PACKAGE).check(MAIN_CLASSES);
    }

    @Test
    void theCoreKnowsNoInfrastructure() {
        CoreIsolationRule.rule().check(MAIN_CLASSES);
    }

    @Test
    void onlyTheRepositoriesUseJooq() {
        DatabaseAccessRule.rule().check(MAIN_CLASSES);
    }

    @Test
    void onlyTheClientsUseAVendorsApi() {
        VendorApiRule.rule().check(MAIN_CLASSES);
    }
}
