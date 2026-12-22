package com.strgmai.deck.config;

import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * At startup, DECK's migrations run, then the deployment's own migrations. The deployment's migrations keep their
 * history in a table of their own. So their version numbers can't clash with DECK's, and a migration that DECK adds
 * later still runs (the design note's D338).
 */
@Configuration(proxyBeanMethods = false)
public class DatabaseMigrations {
    /** Where the deployment's migrations keep their history, beside DECK's own {@code flyway_schema_history}. */
    public static final String DEPLOYMENT_HISTORY_TABLE = "deployment_schema_history";
    /** The deployment's first migration runs on a database that DECK's migrations have already set up. */
    private static final String BEFORE_THE_FIRST_DEPLOYMENT_MIGRATION = "0";

    @Bean
    FlywayMigrationStrategy migrations(final DeploymentMigrationsProperties deploymentMigrations) {
        return flyway -> migrate(flyway, deploymentMigrations);
    }

    /** Runs DECK's migrations with {@code flyway}, then the deployment's, if there are any. */
    public static void migrate(final Flyway flyway, final DeploymentMigrationsProperties deploymentMigrations) {
        flyway.migrate();
        if (!deploymentMigrations.locations().isEmpty()) {
            Flyway.configure()
                    .configuration(flyway.getConfiguration())
                    .locations(deploymentMigrations.locations().toArray(String[]::new))
                    .table(DEPLOYMENT_HISTORY_TABLE)
                    .baselineOnMigrate(true)
                    .baselineVersion(BEFORE_THE_FIRST_DEPLOYMENT_MIGRATION)
                    .load()
                    .migrate();
        }
    }
}
