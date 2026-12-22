package com.strgmai.architecture;

import static com.tngtech.archunit.base.DescribedPredicate.not;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;

/**
 * A module's hand-written main classes: neither its tests, nor test fixtures, nor generated code. ArchUnit's
 * DO_NOT_INCLUDE_TESTS doesn't recognise test fixtures in Gradle's testFixtures output.
 */
public final class MainClasses {
    /** Leaves out Gradle's test fixtures, as classes or a jar: ArchUnit's own DO_NOT_INCLUDE_TESTS keeps them. */
    static final ImportOption DO_NOT_INCLUDE_TEST_FIXTURES = location ->
            !location.contains("/testFixtures/") && !location.contains("-test-fixtures");

    private MainClasses() {}

    /** The hand-written main classes in {@code rootPackage}, and below it. */
    public static JavaClasses in(final String rootPackage) {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .withImportOption(DO_NOT_INCLUDE_TEST_FIXTURES)
                .importPackages(rootPackage)
                .that(not(Packages.GENERATED));
    }
}
