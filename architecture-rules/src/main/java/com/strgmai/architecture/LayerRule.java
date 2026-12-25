package com.strgmai.architecture;

import static com.strgmai.architecture.Packages.ADAPTERS;
import static com.strgmai.architecture.Packages.CONFIGURATION;
import static com.strgmai.architecture.Packages.DOMAIN_EXCEPTIONS;
import static com.strgmai.architecture.Packages.DOMAIN_MODEL;
import static com.strgmai.architecture.Packages.HELPERS;
import static com.strgmai.architecture.Packages.MAPPERS;
import static com.strgmai.architecture.Packages.REPOSITORIES;
import static com.strgmai.architecture.Packages.SERVICES;
import static com.strgmai.architecture.Packages.SHARED_TYPES;
import static com.strgmai.architecture.Packages.UNLAYERED;
import static com.strgmai.architecture.Packages.VIEWS;
import static com.strgmai.architecture.Packages.WEB;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;

/**
 * Dependencies point inwards (the code conventions' §15.26). The driving adapters (web, views) call the core
 * (services). The core reaches the outside world only through ports that it owns. The driven adapters (clients,
 * processes, the host's own state, repositories) implement those ports.
 *
 * <p>A service never uses a repository class, only the port that the repository implements. The domain model and the
 * domain exceptions depend on nothing else.
 *
 * <p>Every class is in a layer, except what {@link Packages#UNLAYERED} names. The layers ignore a dependency on a class
 * outside them. So a new package fails the build until someone puts it in a layer, rather than escaping the layer rule
 * unseen (dealer-deck #547's review, 2026-12-25).
 *
 * <p>A module's helpers are in no layer, so the layers can't check what a helper uses. A helper uses only the JDK,
 * JSpecify, the shared types and other helpers. It holds no state, so each of its fields is static and final. So a
 * helper can't carry a framework's or an adapter's type into a layer that may not use it (dealer-deck #549's review,
 * 2026-12-25). A static and final collection could still hold state, which the rule can't see.
 *
 * <p>Each layer's rule is outgoing (mayOnlyAccessLayers). A module's test imports only its own classes, so an incoming
 * rule would never see a dependency on another module's class.
 */
public final class LayerRule {
    private static final ArchRule LAYERS = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .ensureAllClassesAreContainedInArchitectureIgnoring(UNLAYERED)
            .withOptionalLayers(true)
            .layer("Web").definedBy(WEB)
            .layer("Views").definedBy(VIEWS)
            .layer("Mappers").definedBy(MAPPERS)
            .layer("Services").definedBy(SERVICES)
            .layer("Repositories").definedBy(REPOSITORIES)
            .layer("Adapters").definedBy(ADAPTERS)
            .layer("Configuration").definedBy(CONFIGURATION)
            .layer("Model").definedBy(DOMAIN_MODEL)
            .layer("Exceptions").definedBy(DOMAIN_EXCEPTIONS)
            .whereLayer("Web").mayOnlyAccessLayers("Services", "Mappers", "Model", "Exceptions", "Configuration")
            .whereLayer("Views").mayOnlyAccessLayers("Services", "Mappers", "Model", "Exceptions", "Configuration")
            .whereLayer("Mappers").mayOnlyAccessLayers("Model", "Exceptions")
            .whereLayer("Services").mayOnlyAccessLayers("Model", "Exceptions", "Configuration")
            .whereLayer("Repositories").mayOnlyAccessLayers("Services", "Model", "Exceptions", "Configuration")
            .whereLayer("Adapters").mayOnlyAccessLayers("Services", "Model", "Exceptions", "Configuration")
            .whereLayer("Model").mayOnlyAccessLayers("Exceptions")
            .whereLayer("Exceptions").mayOnlyAccessLayers("Model");
    private static final ArchRule HELPERS_USE_PLAIN_JAVA = classes()
            .that(HELPERS)
            .should()
            .onlyDependOnClassesThat(
                    resideInAnyPackage("java..", "org.jspecify..")
                            .or(SHARED_TYPES)
                            .or(HELPERS)
            )
            .allowEmptyShould(true);
    private static final ArchRule HELPERS_HOLD_NO_STATE = fields()
            .that()
            .areDeclaredInClassesThat(HELPERS)
            .should()
            .beStatic()
            .andShould()
            .beFinal()
            .allowEmptyShould(true);

    private LayerRule() {}

    /**
     * The layers, the helpers' limits, and the rule that the core owns its ports' types. A service uses none of its
     * own module's client packages, including their model. A client library's domain types (deck-client's model) stay
     * allowed (the code conventions' §15.15).
     */
    public static ArchRule rule(final String rootPackage) {
        return CompositeArchRule.of(LAYERS)
                .and(HELPERS_USE_PLAIN_JAVA)
                .and(HELPERS_HOLD_NO_STATE)
                .and(noClasses()
                        .that(SERVICES)
                        .should()
                        .dependOnClassesThat()
                        .resideInAPackage(rootPackage + "..client..")
                        .allowEmptyShould(true))
                .as("dependencies point inwards, and the core owns its ports' types");
    }
}
