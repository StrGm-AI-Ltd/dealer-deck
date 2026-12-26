package com.strgmai.deck.config;

import static com.strgmai.deck.config.DatabaseMigrations.DEPLOYMENT_HISTORY_TABLE;
import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.repository.TestDatabase;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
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

    /**
     * A deployment that holds a profile name from before D432, in another form. DECK's migration V5 fails on it, and
     * stays pending with nothing applied. So DECK doesn't start until the name is fixed, and then V5 runs.
     */
    @Test
    void aProfileNameInAnotherFormHoldsBackTheFormsMigrationUntilItIsFixed() {
        final var databaseName = "before_the_form";
        try {
            final var dataSource = TestDatabase.newDatabase(databaseName);
            flywayUpTo(dataSource, "4").migrate();
            final var dslContext = DSL.using(dataSource, SQLDialect.POSTGRES);
            final var definitionId = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
            dslContext.insertInto(MODEL_DEFINITION)
                    .set(MODEL_DEFINITION.ID, definitionId)
                    .set(MODEL_DEFINITION.NAME, "Qwen3-8B")
                    .execute();
            dslContext.insertInto(MODEL_PROFILE)
                    .set(MODEL_PROFILE.NAME, "boards/qwen 3")
                    .set(MODEL_PROFILE.MODEL_DEFINITION_ID, definitionId)
                    .set(MODEL_PROFILE.CONTEXT_WINDOW, 32768)
                    .set(MODEL_PROFILE.CAPABILITIES, new String[] {})
                    .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, "qwen3-8b")
                    .execute();
            final var flyway = flywayUpTo(dataSource, "5");

            assertThatThrownBy(flyway::migrate)
                    .hasMessageContaining("model_profile_name_has_placement_form");
            assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("4");

            dslContext.update(MODEL_PROFILE)
                    .set(MODEL_PROFILE.NAME, "boards/qwen3")
                    .execute();
            flyway.migrate();
            assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
        } finally {
            TestDatabase.dropDatabase(databaseName);
        }
    }

    /** A Flyway that runs DECK's own migrations on {@code dataSource}, up to {@code targetVersion}. */
    private static Flyway flywayUpTo(final DataSource dataSource, final String targetVersion) {
        return Flyway.configure()
                .dataSource(dataSource)
                .defaultSchema("public")
                .target(targetVersion)
                .load();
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
