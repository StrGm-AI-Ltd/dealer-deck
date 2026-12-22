package com.strgmai.architecture;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.lang.ArchRule;

/**
 * No cycles between a module's packages (the code conventions' §15.26). For example, a cycle between service and client
 * means that a port's types live in the adapter's package. Every package is a slice of its own. So a cycle between a
 * package and its own subpackage (service and service.capacity) counts too (#444).
 */
public final class PackageCycleRule {
    private PackageCycleRule() {}

    public static ArchRule rule(final String rootPackage) {
        return slices()
                .matching(rootPackage + ".(**)")
                .should()
                .beFreeOfCycles()
                .allowEmptyShould(true)
                .as("no cycles between the packages of " + rootPackage);
    }
}
