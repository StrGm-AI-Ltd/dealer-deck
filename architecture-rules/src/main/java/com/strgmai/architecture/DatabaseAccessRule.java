package com.strgmai.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;

/** Database access is a layer of its own: only the repositories, and jOOQ's generated classes, use jOOQ (§15.19). */
public final class DatabaseAccessRule {
    private static final ArchRule ONLY_REPOSITORIES_USE_JOOQ = noClasses()
            .that()
            .resideOutsideOfPackages("com.strgmai..repository..", "com.strgmai..jooq..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("org.jooq..", "com.strgmai..jooq..")
            .allowEmptyShould(true)
            .as("only the repositories use jOOQ");

    private DatabaseAccessRule() {}

    public static ArchRule rule() {
        return ONLY_REPOSITORIES_USE_JOOQ;
    }
}
