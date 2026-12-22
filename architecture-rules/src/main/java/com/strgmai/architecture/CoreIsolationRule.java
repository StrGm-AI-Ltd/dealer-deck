package com.strgmai.architecture;

import static com.strgmai.architecture.Packages.ADAPTERS;
import static com.strgmai.architecture.Packages.DOMAIN_EXCEPTIONS;
import static com.strgmai.architecture.Packages.DOMAIN_MODEL;
import static com.strgmai.architecture.Packages.SERVICES;
import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;

/**
 * The core (services, domain model, domain exceptions) knows no infrastructure (the code conventions' §15.11, §15.15,
 * §15.17). It uses no web or servlet types, no jOOQ and no Jackson. It also knows no adapter's own failure, which the
 * adapter translates. Outside the adapters, nothing uses a low-level HTTP client (§15.15).
 */
public final class CoreIsolationRule {
    private static final ArchRule CORE_KNOWS_NO_INFRASTRUCTURE = CompositeArchRule
            .of(noClasses()
                    .that(SERVICES.or(DOMAIN_MODEL).or(DOMAIN_EXCEPTIONS))
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "org.springframework.http..",
                            "org.springframework.web..",
                            "jakarta.servlet..",
                            "org.jooq..",
                            "com.strgmai..jooq..",
                            "tools.jackson..",
                            "com.fasterxml.jackson..",
                            "com.strgmai..client.exception..",
                            "org.springframework.dao.."
                    )
                    .allowEmptyShould(true))
            .and(noClasses()
                    .that(not(ADAPTERS))
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(
                            "org.springframework.web.client..",
                            "org.springframework.web.service..",
                            "org.springframework.web.reactive.function.client..",
                            "java.net.http.."
                    )
                    .allowEmptyShould(true))
            .as("the core knows no infrastructure, and only adapters use HTTP clients");

    private CoreIsolationRule() {}

    public static ArchRule rule() {
        return CORE_KNOWS_NO_INFRASTRUCTURE;
    }
}
