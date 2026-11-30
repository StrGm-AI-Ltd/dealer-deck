package ai.strgm.dealer;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/**
 * Database access stays in its own layer: only the repositories, and jOOQ's generated classes, use jOOQ. A plain JUnit
 * test over ArchUnit's core: ArchUnit's own JUnit 5 engine is built on JUnit Platform 1.x, which clashes with JUnit 6.
 */
class DatabaseAccessTest {
    private static final ArchRule ONLY_REPOSITORIES_USE_JOOQ = noClasses()
            .that()
            .resideOutsideOfPackages("ai.strgm.dealer.repository..", "ai.strgm.dealer.jooq..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("org.jooq..", "ai.strgm.dealer.jooq..");

    @Test
    void onlyTheRepositoriesUseJooq() {
        final var mainClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("ai.strgm.dealer");

        ONLY_REPOSITORIES_USE_JOOQ.check(mainClasses);
    }
}
