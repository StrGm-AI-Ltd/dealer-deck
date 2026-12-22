package com.strgmai.dealer.repository;

import static com.strgmai.dealer.repository.TestDatabase.SCHEMA;
import static org.assertj.core.api.Assertions.assertThat;

import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

/** The setup that every repository's tests share: a migrated PostgreSQL, and a reset to a known state. */
class TestDatabaseTest {
    private static final String PROBE_TABLE = SCHEMA + ".reset_probe";

    @Test
    void theDatabaseHasDealersMigrationsApplied() {
        final var dslContext = TestDatabase.dslContext();

        assertThat(dslContext.meta().getSchemas(SCHEMA)).hasSize(1);
        assertThat(
                dslContext.fetchValue(
                        "select count(*) from public.flyway_schema_history where version = '1' and success"
                )
        )
                .isEqualTo(1L);
    }

    @Test
    void resetEmptiesEveryTableInDealersSchema() {
        final var dslContext = TestDatabase.dslContext();
        dslContext.execute(
                "create table " + PROBE_TABLE + " (id bigint generated always as identity primary key, name text)"
        );
        try {
            dslContext.execute("insert into " + PROBE_TABLE + " (name) values ('first')");

            TestDatabase.reset();

            assertThat(dslContext.fetchCount(DSL.table(PROBE_TABLE))).isZero();
            dslContext.execute("insert into " + PROBE_TABLE + " (name) values ('after the reset')");
            assertThat(dslContext.fetchValue("select id from " + PROBE_TABLE)).isEqualTo(1L);
        } finally {
            dslContext.execute("drop table " + PROBE_TABLE);
        }
    }

    @Test
    void resetLeavesASchemaWithoutTablesAsItIs() {
        TestDatabase.reset();

        assertThat(TestDatabase.dslContext().meta().getSchemas(SCHEMA).getFirst().getTables())
                .isEmpty();
    }
}
