package com.strgmai.dealer.ui;

import com.strgmai.architecture.CoreIsolationRule;
import com.strgmai.architecture.DatabaseAccessRule;
import com.strgmai.architecture.DomainModelRule;
import com.strgmai.architecture.GeneratedApiRule;
import com.strgmai.architecture.MainClasses;
import com.strgmai.architecture.PackageCycleRule;
import com.strgmai.architecture.VendorApiRule;
import com.tngtech.archunit.core.domain.JavaClasses;
import org.junit.jupiter.api.Test;

/**
 * The dashboard follows the hexagonal architecture's rules (the code conventions' §15.26). The test checks the rules
 * against the dashboard's own main classes, except for the layers. The dashboard's read-only view calls its clients
 * directly, with no service between them. The dashboard is also retired in v0.7 (D386). So it's exempt from LayerRule.
 */
class ArchitectureTest {
    private static final String ROOT_PACKAGE = "com.strgmai.dealer.ui";
    private static final JavaClasses MAIN_CLASSES = MainClasses.in(ROOT_PACKAGE);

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
