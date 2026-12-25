package com.strgmai.architecture;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.ENUMS;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleName;
import static com.tngtech.archunit.core.domain.properties.CanBeAnnotated.Predicates.annotatedWith;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;

/** What each package by responsibility holds in every module, as ArchUnit predicates (the code conventions' §15.12). */
public final class Packages {
    /** OpenAPI Generator's and jOOQ's code: never checked, only depended on. */
    public static final DescribedPredicate<JavaClass> GENERATED =
            resideInAnyPackage("com.strgmai..api..", "com.strgmai..jooq..").as("generated code");
    /** The models, servers and clients OpenAPI Generator makes from the API documents. */
    public static final DescribedPredicate<JavaClass> GENERATED_API =
            resideInAPackage("com.strgmai..api..").as("generated API code");
    /** The API documents' enums, which every layer shares (D132, D144). */
    public static final DescribedPredicate<JavaClass> GENERATED_API_ENUMS =
            resideInAPackage("com.strgmai..api.model..").and(ENUMS).as("generated API enums");
    /** The domain types a client returns (the code conventions' §15.15). */
    public static final DescribedPredicate<JavaClass> CLIENT_MODEL =
            resideInAPackage("com.strgmai..client.model..").as("clients' domain types");
    /**
     * The driven adapters: clients of other services, with their own exceptions and settings, processes, and the host's
     * own state.
     */
    public static final DescribedPredicate<JavaClass> ADAPTERS =
            resideInAnyPackage(
                    "com.strgmai..client..",
                    "com.strgmai..process..",
                    "com.strgmai..host.."
            )
                    .and(not(CLIENT_MODEL))
                    .and(not(GENERATED))
                    .as("adapters");
    /** The driving adapters over HTTP: controllers, their exception handlers, and the security filters. */
    public static final DescribedPredicate<JavaClass> WEB =
            resideInAnyPackage("com.strgmai..controller..", "com.strgmai..security..").as("web");
    public static final DescribedPredicate<JavaClass> VIEWS = resideInAPackage("com.strgmai..view..").as("views");
    public static final DescribedPredicate<JavaClass> MAPPERS = resideInAPackage("com.strgmai..mapper..").as("mappers");
    public static final DescribedPredicate<JavaClass> SERVICES = resideInAPackage("com.strgmai..service..").as("services");
    public static final DescribedPredicate<JavaClass> REPOSITORIES =
            resideInAPackage("com.strgmai..repository..").as("repositories");
    /** The domain model: a module's own, and the domain types its clients return. */
    public static final DescribedPredicate<JavaClass> DOMAIN_MODEL =
            resideInAPackage("com.strgmai..model..").and(not(GENERATED)).as("domain model");
    public static final DescribedPredicate<JavaClass> DOMAIN_EXCEPTIONS =
            resideInAPackage("com.strgmai..exception..")
                    .and(not(resideInAPackage("com.strgmai..client.exception..")))
                    .as("domain exceptions");
    public static final DescribedPredicate<JavaClass> CONFIGURATION =
            resideInAPackage("com.strgmai..config..")
                    .and(not(resideInAPackage("com.strgmai..client.config..")))
                    .as("configuration");
    /** The microtypes and the helpers that every module shares (the types module). */
    public static final DescribedPredicate<JavaClass> SHARED_TYPES =
            resideInAnyPackage("com.strgmai.types..", "com.strgmai.util..").as("shared types");
    /** The stateless helpers in a module's own {@code util} package (the code conventions' §15.12). */
    public static final DescribedPredicate<JavaClass> HELPERS =
            resideInAPackage("com.strgmai..util..").and(not(SHARED_TYPES)).as("helpers");
    /**
     * What no layer holds, by design: generated code, an application's main class, and a package's
     * {@code package-info}, which holds only its documentation. {@link MainClasses} leaves generated code out already;
     * this keeps the rule right for a caller that imports it. The shared types aren't layered either, since that
     * library has no core to protect (the code conventions' §15.26). Nor are the stateless helpers in a module's
     * {@code util}, which every layer but the domain model may use (the code conventions' §15.12).
     */
    public static final DescribedPredicate<JavaClass> UNLAYERED = GENERATED
            .or(annotatedWith("org.springframework.boot.autoconfigure.SpringBootApplication"))
            .or(simpleName("package-info"))
            .or(SHARED_TYPES)
            .or(HELPERS)
            .as("generated code, applications, package documentation, shared types and helpers");

    private Packages() {}
}
