package com.strgmai.deck.config;

import static com.strgmai.deck.config.DatabaseMigrations.DEPLOYMENT_HISTORY_TABLE;
import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.deck.repository.TestDatabase;
import com.strgmai.deck.repository.TestDatabaseConfiguration;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jooq.test.autoconfigure.JooqTest;
import org.springframework.context.annotation.Import;

/**
 * A DECK server's database, as its context builds it. Flyway runs at startup and keeps its history in {@code public}.
 * Then the deployment's migrations run. The context sets up jOOQ for PostgreSQL. jOOQ's test slice doesn't include
 * Flyway, so the test imports it.
 */
@JooqTest(properties = {"spring.flyway.default-schema=public", "deck.deployment-migrations.locations=classpath:db/test-deployment"})
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({TestDatabaseConfiguration.class, DatabaseMigrations.class})
@EnableConfigurationProperties(DeploymentMigrationsProperties.class)
class DatabaseConfigurationTest {
    @Autowired
    private DSLContext dslContext;
    @Autowired
    private Flyway flyway;

    @BeforeAll
    static void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    @Test
    void decksAndTheDeploymentsMigrationsRanAtStartup() {
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(dslContext.meta().getTables(DEPLOYMENT_HISTORY_TABLE)).hasSize(1);
        assertThat(dslContext.fetchCount(DECK_SETTINGS)).isEqualTo(1);
    }

    @Test
    void decksHistoryStaysInPublicWhateverTheConnectionsSchema() {
        assertThat(flyway.getConfiguration().getDefaultSchema()).isEqualTo("public");
        assertThat(
                dslContext.meta().getSchemas("public").getFirst().getTable("flyway_schema_history")
        )
                .isNotNull();
    }

    @Test
    void jooqSpeaksPostgresql() {
        assertThat(dslContext.dialect()).isEqualTo(SQLDialect.POSTGRES);
        assertThat(dslContext.fetchValue("select 1")).isEqualTo(1);
    }
}
