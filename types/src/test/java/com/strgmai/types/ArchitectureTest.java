package com.strgmai.types;

import com.strgmai.architecture.CoreIsolationRule;
import com.strgmai.architecture.DatabaseAccessRule;
import com.strgmai.architecture.DomainModelRule;
import com.strgmai.architecture.GeneratedApiRule;
import com.strgmai.architecture.LayerRule;
import com.strgmai.architecture.MainClasses;
import com.strgmai.architecture.PackageCycleRule;
import com.strgmai.architecture.VendorApiRule;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The shared types follow the hexagonal architecture's rules (the code conventions' §15.26). The rules apply in each of
 * their two root packages: the microtypes, and the stateless helpers. A library of shared types has no core of its own
 * to protect.
 */
class ArchitectureTest {
    private static final List<String> ROOT_PACKAGES = List.of("com.strgmai.types", "com.strgmai.util");

    @Test
    void eachRootPackageKeepsTheRules() {
        ROOT_PACKAGES.forEach(rootPackage -> {
            final var mainClasses = MainClasses.in(rootPackage);
            LayerRule.rule(rootPackage).check(mainClasses);
            DomainModelRule.rule().check(mainClasses);
            GeneratedApiRule.rule().check(mainClasses);
            PackageCycleRule.rule(rootPackage).check(mainClasses);
            CoreIsolationRule.rule().check(mainClasses);
            DatabaseAccessRule.rule().check(mainClasses);
            VendorApiRule.rule().check(mainClasses);
        });
    }
}
