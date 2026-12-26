package com.strgmai.deck.repository;

import static com.strgmai.deck.config.DatabaseMigrations.DEPLOYMENT_HISTORY_TABLE;
import static java.util.Objects.requireNonNull;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The PostgreSQL that a DECK module's database tests run against. One container serves the whole test run, in the image
 * that the build pins. The database is migrated with DECK's own migrations. The tests log in to it as {@code deck}, as
 * a DECK server does.
 * <p>
 * A repository's tests use {@link #dslContext()}, with no Spring context. They start from a known state with
 * {@link #reset()}. A Spring test imports {@link TestDatabaseConfiguration}.
 */
public final class TestDatabase {
    /** DECK's schema, which its first migration creates. */
    public static final String SCHEMA = "deck";
    private static final String USER = "deck";
    private static final PostgreSQLContainer CONTAINER = startedAndMigrated();

    private TestDatabase() {
    }

    /** A jOOQ context on the test database, as a repository gets one in DECK. */
    public static DSLContext dslContext() {
        return DSL.using(dataSource(), SQLDialect.POSTGRES);
    }

    /**
     * Empties every table in DECK's schema, and forgets the deployment's migrations. So a test starts from a known
     * state, and the next Spring context runs the migrations again.
     */
    public static void reset() {
        final var dslContext = dslContext();
        final var tables = dslContext.meta()
                .getSchemas(SCHEMA)
                .stream()
                .flatMap(schema -> schema.getTables().stream())
                .filter(table -> table.getTableType().isTable())
                .toList();
        if (!tables.isEmpty()) {
            dslContext.truncate(tables)
                    .restartIdentity()
                    .cascade()
                    .execute();
        }
        dslContext.dropTableIfExists(DSL.name("public", DEPLOYMENT_HISTORY_TABLE))
                .execute();
    }

    /** A Flyway that migrates the test database as DECK's own migrations do: its history in {@code public}. */
    public static Flyway flyway(final String... extraLocations) {
        final var locations = new String[extraLocations.length + 1];
        locations[0] = "classpath:db/migration";
        System.arraycopy(extraLocations, 0, locations, 1, extraLocations.length);
        return Flyway.configure()
                .dataSource(dataSource())
                .defaultSchema("public")
                .locations(locations)
                .load();
    }

    /** A new, empty database in the shared container, for a test of a migration on rows that came before it. */
    public static DataSource newDatabase(final String databaseName) {
        dslContext().execute("CREATE DATABASE {0}", DSL.name(databaseName));
        return dataSourceOf(databaseName);
    }

    /** Removes a database that {@link #newDatabase} made, and closes any connection still open to it. */
    public static void dropDatabase(final String databaseName) {
        dslContext().execute("DROP DATABASE IF EXISTS {0} WITH (FORCE)", DSL.name(databaseName));
    }

    /** The shared container, for Spring's connection to it. */
    static PostgreSQLContainer container() {
        return CONTAINER;
    }

    private static PostgreSQLContainer startedAndMigrated() {
        final var image = requireNonNull(System.getProperty("deck.test.postgres-image"),
                "the build sets deck.test.postgres-image: run the tests through Gradle");
        final var container = new PostgreSQLContainer(image)
                .withUsername(USER)
                .withDatabaseName(SCHEMA);
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .defaultSchema("public")
                .load()
                .migrate();
        return container;
    }

    private static DataSource dataSource() {
        return dataSourceOf(CONTAINER.getDatabaseName());
    }

    private static DataSource dataSourceOf(final String databaseName) {
        final var dataSource = new PGSimpleDataSource();
        dataSource.setServerNames(new String[] {CONTAINER.getHost()});
        dataSource.setPortNumbers(new int[] {CONTAINER.getFirstMappedPort()});
        dataSource.setDatabaseName(databaseName);
        dataSource.setUser(CONTAINER.getUsername());
        dataSource.setPassword(CONTAINER.getPassword());
        return dataSource;
    }
}
