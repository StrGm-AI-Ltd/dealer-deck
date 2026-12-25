package com.strgmai.architecture;

import static com.strgmai.architecture.MainClasses.DO_NOT_INCLUDE_TEST_FIXTURES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.Location;
import com.tngtech.archunit.lang.ArchRule;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Each rule against small sample packages. A package that keeps the rule passes. A package that breaks the rule fails,
 * and the failure names the class that broke the rule. These tests are the rules' standing probes (the code
 * conventions' §15.26).
 */
class ArchitectureRulesTest {
    private static final String SAMPLES = "com.strgmai.samples";

    @Test
    void portsAndAdaptersKeepTheLayers() {
        final var kept = SAMPLES + ".layers.kept";

        LayerRule.rule(kept).check(classesIn(kept));
    }

    @Test
    void aServiceUsingAnAdapterBreaksTheLayers() {
        assertBreaks(LayerRule.rule(SAMPLES + ".layers.serviceusesadapter"), "layers.serviceusesadapter", "BoardsClient");
    }

    /** A host adapter is an adapter too, so a service reaches it only through a port (D429's host package). */
    @Test
    void aServiceUsingAHostAdapterBreaksTheLayers() {
        assertBreaks(
                LayerRule.rule(SAMPLES + ".layers.serviceuseshost"),
                "layers.serviceuseshost",
                "HostLinks"
        );
    }

    /** A class that no layer holds breaks the layers, so a new package can't escape the layer rule unseen. */
    @Test
    void aClassOutsideEveryLayerBreaksTheLayers() {
        assertBreaks(
                LayerRule.rule(SAMPLES + ".layers.outsidealayer"),
                "layers.outsidealayer",
                "Stray"
        );
    }

    /**
     * Only Spring Boot's annotation makes a class an application's main class, so a class named like one is in no
     * layer. Each module's own ArchitectureTest shows that its annotated main class passes.
     */
    @Test
    void aClassNamedLikeAnApplicationBreaksTheLayers() {
        assertBreaks(
                LayerRule.rule(SAMPLES + ".layers.namedlikeanapplication"),
                "layers.namedlikeanapplication",
                "StrayApplication"
        );
    }

    /** A helper uses only plain Java, so it can't carry an adapter's type into a layer that may not use it. */
    @Test
    void aHelperUsingAnAdapterBreaksTheLayers() {
        assertBreaks(
                LayerRule.rule(SAMPLES + ".layers.helperusesanadapter"),
                "layers.helperusesanadapter",
                "BoardReports"
        );
    }

    /** A helper holds no state: a field that isn't static breaks the rule, and so does one that isn't final. */
    @Test
    void aHelperHoldingStateBreaksTheLayers() {
        final var rule = LayerRule.rule(SAMPLES + ".layers.helperholdsstate");

        assertBreaks(rule, "layers.helperholdsstate", "BoardLookups.namePrefix");
        assertBreaks(rule, "layers.helperholdsstate", "BoardLookups.lookupCount");
    }

    @Test
    void aServiceUsingARepositoryBreaksTheLayers() {
        assertBreaks(
                LayerRule.rule(SAMPLES + ".layers.serviceusesrepository"),
                "layers.serviceusesrepository",
                "BoardTable"
        );
    }

    @Test
    void aPortsTypeInTheAdaptersPackageBreaksTheLayers() {
        assertBreaks(LayerRule.rule(SAMPLES + ".layers.porttypesinclient"), "layers.porttypesinclient", "BoardReport");
    }

    @Test
    void aDomainModelOfPlainJavaKeepsItsRule() {
        DomainModelRule.rule().check(classesIn(SAMPLES + ".domain.kept"));
    }

    @Test
    void aDomainModelHoldingConfigurationBreaksItsRule() {
        assertBreaks(DomainModelRule.rule(), "domain.broken", "LeaseSettings");
    }

    @Test
    void generatedModelsInControllersAndGeneratedEnumsInServicesKeepTheirRule() {
        GeneratedApiRule.rule().check(classesIn(SAMPLES + ".generated.kept"));
    }

    @Test
    void aGeneratedModelInAServiceBreaksItsRule() {
        assertBreaks(GeneratedApiRule.rule(), "generated.broken", "LeaseDto");
    }

    @Test
    void packagesDependingOneWayHaveNoCycle() {
        final var kept = SAMPLES + ".cycles.kept";

        PackageCycleRule.rule(kept).check(classesIn(kept));
    }

    @Test
    void packagesDependingBothWaysHaveACycle() {
        assertBreaks(PackageCycleRule.rule(SAMPLES + ".cycles.broken"), "cycles.broken", "Beta");
    }

    @Test
    void aPackageUsingItsSubpackageOneWayHasNoCycle() {
        final var kept = SAMPLES + ".cycles.subpackagekept";

        PackageCycleRule.rule(kept).check(classesIn(kept));
    }

    /** A cycle between a package and its own subpackage is a cycle too (#444). */
    @Test
    void aPackageAndItsSubpackageDependingBothWaysHaveACycle() {
        assertBreaks(PackageCycleRule.rule(SAMPLES + ".cycles.subpackage"), "cycles.subpackage", "Capacity");
    }

    @Test
    void anAdapterUsingAnHttpClientKeepsTheCoreIsolated() {
        CoreIsolationRule.rule().check(classesIn(SAMPLES + ".core.kept"));
    }

    @Test
    void aServiceUsingAnHttpClientBreaksTheCoresIsolation() {
        assertBreaks(CoreIsolationRule.rule(), "core.httpclient", "HttpClient");
    }

    @Test
    void aServiceSeeingAnAdaptersOwnFailureBreaksTheCoresIsolation() {
        assertBreaks(CoreIsolationRule.rule(), "core.adapterfailure", "WorkerDownException");
    }

    @Test
    void aRepositoryUsingJooqKeepsDatabaseAccessInItsLayer() {
        DatabaseAccessRule.rule().check(classesIn(SAMPLES + ".database.kept"));
    }

    @Test
    void aServiceUsingJooqBreaksDatabaseAccess() {
        assertBreaks(DatabaseAccessRule.rule(), "database.broken", "Tables");
    }

    @Test
    void aClientUsingAVendorsApiKeepsItsRule() {
        VendorApiRule.rule().check(classesIn(SAMPLES + ".vendor.kept"));
    }

    @Test
    void aServiceUsingAVendorsApiBreaksItsRule() {
        assertBreaks(VendorApiRule.rule(), "vendor.broken", "ChatApi");
    }

    /** The main classes leave out tests and Gradle's test fixtures. The samples here are all test classes. */
    @Test
    void mainClassesLeaveOutTestsAndTestFixtures() {
        assertThat(MainClasses.in(SAMPLES)).isEmpty();
        assertThat(DO_NOT_INCLUDE_TEST_FIXTURES.includes(location("file:/repo/deck/build/classes/java/main/A.class")))
                .isTrue();
        assertThat(DO_NOT_INCLUDE_TEST_FIXTURES.includes(location("file:/repo/deck/build/classes/java/testFixtures/A.class")))
                .isFalse();
        assertThat(DO_NOT_INCLUDE_TEST_FIXTURES.includes(location("jar:file:/repo/deck-0.5.0-test-fixtures.jar!/A.class")))
                .isFalse();
    }

    /** Every class in {@code packageName}, tests included: the samples are test classes. */
    private static JavaClasses classesIn(final String packageName) {
        return new ClassFileImporter().importPackages(packageName);
    }

    /** {@code rule} fails on the samples in {@code samplePackage}, naming {@code offender}. */
    private static void assertBreaks(
            final ArchRule rule,
            final String samplePackage,
            final String offender
    ) {
        final var samples = classesIn(SAMPLES + "." + samplePackage);

        assertThatThrownBy(() -> rule.check(samples))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(offender);
    }

    private static Location location(final String uri) {
        return Location.of(URI.create(uri));
    }
}
