package com.strgmai.deck.config;

import static com.strgmai.deck.config.DatabaseMigrations.DEPLOYMENT_HISTORY_TABLE;
import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.repository.TestDatabase;
import java.util.List;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** DECK's migrations, then the deployment's, each with a history table of its own (the design note's D338). */
class DatabaseMigrationsTest {
    private static final DeploymentMigrationsProperties TEST_DEPLOYMENT =
            new DeploymentMigrationsProperties(List.of("classpath:db/test-deployment"));
    private static final DeploymentMigrationsProperties NO_DEPLOYMENT = new DeploymentMigrationsProperties(
            List.of()
    );
    /**
     * A migration of DECK's that comes after the deployment's migrations have run. It sits in a location of its own.
     */
    private static final String LATER_MIGRATION = "classpath:db/test-later-migration";
    /** The later migration's version: after any of DECK's own. */
    private static final String LATER_VERSION = "1000";

    @BeforeEach
    void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    @Test
    void theDeploymentsMigrationsRunAfterDecksWithAHistoryOfTheirOwn() {
        DatabaseMigrations.migrate(TestDatabase.flyway(), TEST_DEPLOYMENT);

        assertThat(TestDatabase.dslContext().fetchCount(DECK_SETTINGS)).isEqualTo(1);
        assertThat(appliedDeploymentVersions()).containsExactly("0", "1");
    }

    @Test
    void runningThemAgainChangesNothing() {
        DatabaseMigrations.migrate(TestDatabase.flyway(), TEST_DEPLOYMENT);
        DatabaseMigrations.migrate(TestDatabase.flyway(), TEST_DEPLOYMENT);

        assertThat(TestDatabase.dslContext().fetchCount(DECK_SETTINGS)).isEqualTo(1);
        assertThat(appliedDeploymentVersions()).containsExactly("0", "1");
    }

    @Test
    void withoutLocationsOnlyDecksOwnMigrationsRun() {
        DatabaseMigrations.migrate(TestDatabase.flyway(), NO_DEPLOYMENT);

        assertThat(TestDatabase.dslContext().fetchCount(DECK_SETTINGS)).isZero();
        assertThat(TestDatabase.dslContext().meta().getTables(DEPLOYMENT_HISTORY_TABLE)).isEmpty();
    }

    @Test
    void aMigrationThatDeckAddsLaterStillRuns() {
        DatabaseMigrations.migrate(TestDatabase.flyway(), TEST_DEPLOYMENT);
        try {
            final var flyway = TestDatabase.flyway(LATER_MIGRATION);
            DatabaseMigrations.migrate(flyway, TEST_DEPLOYMENT);

            assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo(LATER_VERSION);
            assertThat(appliedDeploymentVersions()).containsExactly("0", "1");
        } finally {
            forgetTheLaterMigration();
        }
    }

    private static List<String> appliedDeploymentVersions() {
        return TestDatabase.dslContext()
                .select(DSL.field("version", String.class))
                .from(DSL.table(DSL.name("public", DEPLOYMENT_HISTORY_TABLE)))
                .where(DSL.field("success", Boolean.class).isTrue())
                .orderBy(DSL.field("installed_rank"))
                .fetch(DSL.field("version", String.class));
    }

    /**
     * The other tests' Flyway doesn't know the later migration, so the later migration mustn't stay in the shared
     * database's history.
     */
    private static void forgetTheLaterMigration() {
        final var dslContext = TestDatabase.dslContext();
        dslContext.dropTableIfExists(DSL.name("deck", "later_migration"))
                .execute();
        dslContext.deleteFrom(DSL.table(DSL.name("public", "flyway_schema_history")))
                .where(DSL.field("version", String.class).eq(LATER_VERSION))
                .execute();
    }
}
