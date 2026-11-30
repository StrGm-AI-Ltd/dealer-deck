package ai.strgm.dealer.repository;

import static ai.strgm.dealer.repository.TestDatabase.SCHEMA;
import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jooq.test.autoconfigure.JooqTest;
import org.springframework.context.annotation.Import;

/**
 * DEALER's database configuration, as its context builds it: Flyway at startup and jOOQ on PostgreSQL. jOOQ's test
 * slice leaves Flyway out, so the test imports it.
 */
@JooqTest
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import(TestDatabaseConfiguration.class)
class DatabaseConfigurationTest {
    @Autowired
    private DSLContext dslContext;
    @Autowired
    private Flyway flyway;

    @Test
    void flywayHasMigratedTheDatabaseAtStartup() {
        assertThat(flyway.info().applied()).hasSameSizeAs(flyway.info().all());
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(dslContext.meta().getSchemas(SCHEMA)).hasSize(1);
    }

    /**
     * {@link TestDatabase} migrated the database before this context's Flyway ran, as DEALER's previous start would
     * have: DEALER starts again on a database it has migrated, although its own schema now comes first in the search
     * path, and keeps Flyway's history in {@code public}.
     */
    @Test
    void aRestartFindsTheMigrationsAppliedAndRunsNone() {
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(dslContext.fetchValue("select count(*) from public.flyway_schema_history where success"))
                .isEqualTo((long) flyway.info().all().length);
    }

    @Test
    void jooqSpeaksPostgresql() {
        assertThat(dslContext.dialect()).isEqualTo(SQLDialect.POSTGRES);
        assertThat(dslContext.fetchValue("select 1")).isEqualTo(1);
    }
}
