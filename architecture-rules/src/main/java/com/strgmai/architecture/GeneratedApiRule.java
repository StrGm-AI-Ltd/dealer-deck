package com.strgmai.architecture;

import static com.strgmai.architecture.Packages.ADAPTERS;
import static com.strgmai.architecture.Packages.GENERATED_API;
import static com.strgmai.architecture.Packages.GENERATED_API_ENUMS;
import static com.strgmai.architecture.Packages.MAPPERS;
import static com.strgmai.architecture.Packages.WEB;
import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;

/**
 * OpenAPI Generator's code stays at the edges (the code conventions' §15.11, D144). Its models are used only in
 * controllers, mappers and clients. Its server interfaces are used only in controllers, and its client interfaces only
 * in clients. Its enums are shared by every layer (D132).
 */
public final class GeneratedApiRule {
    private static final ArchRule GENERATED_API_AT_THE_EDGES = CompositeArchRule
            .of(noClasses()
                    .that(not(WEB.or(MAPPERS).or(ADAPTERS)))
                    .should()
                    .dependOnClassesThat(GENERATED_API.and(not(GENERATED_API_ENUMS)))
                    .allowEmptyShould(true))
            .and(noClasses()
                    .that(not(resideInAPackage("com.strgmai..controller..")))
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("com.strgmai..api.server..")
                    .allowEmptyShould(true))
            .and(noClasses()
                    .that(not(ADAPTERS))
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("com.strgmai..api.client..")
                    .allowEmptyShould(true))
            .as("generated API code stays at the edges");

    private GeneratedApiRule() {}

    public static ArchRule rule() {
        return GENERATED_API_AT_THE_EDGES;
    }
}
