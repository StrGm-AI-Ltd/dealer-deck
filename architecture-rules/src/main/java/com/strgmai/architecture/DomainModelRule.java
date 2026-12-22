package com.strgmai.architecture;

import static com.strgmai.architecture.Packages.DOMAIN_EXCEPTIONS;
import static com.strgmai.architecture.Packages.DOMAIN_MODEL;
import static com.strgmai.architecture.Packages.GENERATED_API_ENUMS;
import static com.strgmai.architecture.Packages.SHARED_TYPES;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.lang.ArchRule;

/**
 * The domain model is plain Java (the code conventions' §15.26). It depends only on the following:
 * <ul>
 * <li>the JDK (ArchUnit counts primitives, and arrays of them, as part of java.lang);</li>
 * <li>JSpecify;</li>
 * <li>the shared microtypes;</li>
 * <li>other domain types;</li>
 * <li>the domain exceptions;</li>
 * <li>the API documents' enums (D132).</li>
 * </ul>
 * No Spring, Jackson, jOOQ, configuration or adapter.
 */
public final class DomainModelRule {
    private static final ArchRule DOMAIN_MODEL_IS_PLAIN_JAVA = classes()
            .that(DOMAIN_MODEL)
            .should()
            .onlyDependOnClassesThat(
                    resideInAnyPackage("java..", "org.jspecify..")
                            .or(SHARED_TYPES)
                            .or(DOMAIN_MODEL)
                            .or(DOMAIN_EXCEPTIONS)
                            .or(GENERATED_API_ENUMS)
            )
            .allowEmptyShould(true)
            .as("the domain model is plain Java");

    private DomainModelRule() {}

    public static ArchRule rule() {
        return DOMAIN_MODEL_IS_PLAIN_JAVA;
    }
}
