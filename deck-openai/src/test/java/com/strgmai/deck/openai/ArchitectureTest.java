package com.strgmai.deck.openai;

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

/**
 * The OpenAI-compatible DECK server follows the hexagonal architecture (the code conventions' §15.26), checked against
 * its own main classes.
 */
class ArchitectureTest {
    private static final String ROOT_PACKAGE = "com.strgmai.deck.openai";
    private static final JavaClasses MAIN_CLASSES = MainClasses.in(ROOT_PACKAGE);

    // the violations already known are frozen in src/test/archunit_store: a new one fails
    // TODO(#436): OpenAiCompatibleServer uses its ProviderClient adapter directly, not a port
    @Test
    void dependenciesPointInwards() {
        freeze(LayerRule.rule(ROOT_PACKAGE)).check(MAIN_CLASSES);
    }

    @Test
    void theDomainModelIsPlainJava() {
        DomainModelRule.rule().check(MAIN_CLASSES);
    }

    @Test
    void generatedApiCodeStaysAtTheEdges() {
        GeneratedApiRule.rule().check(MAIN_CLASSES);
    }

    @Test
    void noCyclesBetweenPackages() {
        PackageCycleRule.rule(ROOT_PACKAGE).check(MAIN_CLASSES);
    }

    // the violations already known are frozen in src/test/archunit_store: a new one fails
    // TODO(#425): DECK's core writes the wire format, with Jackson's ObjectMapper
    @Test
    void theCoreKnowsNoInfrastructure() {
        freeze(CoreIsolationRule.rule()).check(MAIN_CLASSES);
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
