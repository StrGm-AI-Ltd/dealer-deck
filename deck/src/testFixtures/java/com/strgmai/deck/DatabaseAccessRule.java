package com.strgmai.deck;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Database access stays in its own layer: in every DECK module, only the repositories, and jOOQ's generated classes, use
 * jOOQ. Each module's {@code DatabaseAccessTest} checks it against its own main classes, from a plain JUnit test over
 * ArchUnit's core: ArchUnit's own JUnit 5 engine is built on JUnit Platform 1.x, which clashes with JUnit 6.
 */
public final class DatabaseAccessRule {
    private static final ArchRule ONLY_REPOSITORIES_USE_JOOQ = noClasses()
            .that()
            .resideOutsideOfPackages("com.strgmai.deck.repository..", "com.strgmai.deck.jooq..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("org.jooq..", "com.strgmai.deck.jooq..");

    private DatabaseAccessRule() {}

    /** Fails if a main class in {@code packageName}, or below it, uses jOOQ outside the repositories. */
    public static void checkMainClassesIn(final String packageName) {
        final var mainClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(packageName);

        ONLY_REPOSITORIES_USE_JOOQ.check(mainClasses);
    }
}
