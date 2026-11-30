package ai.strgm.dealer.repository;

import static java.util.Objects.requireNonNull;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The PostgreSQL that DEALER's database tests run against: one container for the whole test run, in the image the build
 * pins, migrated with DEALER's own Flyway migrations. A repository's tests use {@link #dslContext()}, with no Spring
 * context, and start from a known state with {@link #reset()}. A Spring test imports {@link TestDatabaseConfiguration}.
 */
public final class TestDatabase {
    /** DEALER's schema, which its first migration creates. */
    static final String SCHEMA = "dealer";
    /**
     * The user DEALER logs in as by default (application.yml), and compose.yaml's database has: PostgreSQL's search path
     * starts with the user's own schema ({@code "$user", public}), so once the first migration has created DEALER's
     * schema, it's the one a new connection is in.
     */
    private static final String USER = "dealer";
    private static final PostgreSQLContainer CONTAINER = startedAndMigrated();

    private TestDatabase() {
    }

    /** A jOOQ context on the test database, as a repository gets one in DEALER. */
    public static DSLContext dslContext() {
        return DSL.using(dataSource(), SQLDialect.POSTGRES);
    }

    /** Empties every table in DEALER's schema, and restarts their identities, so a test starts from a known state. */
    public static void reset() {
        final var dslContext = dslContext();
        final var tables = dslContext.meta()
                .getSchemas(SCHEMA)
                .stream()
                .flatMap(schema -> schema.getTables().stream())
                .toList();
        dslContext.truncate(tables)
                .restartIdentity()
                .cascade()
                .execute();
    }

    /** The shared container, for Spring's service connection. */
    static PostgreSQLContainer container() {
        return CONTAINER;
    }

    private static PostgreSQLContainer startedAndMigrated() {
        final var image = requireNonNull(System.getProperty("dealer.test.postgres-image"),
                "the build sets dealer.test.postgres-image: run the tests through Gradle");
        final var container = new PostgreSQLContainer(image).withUsername(USER);
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .load()
                .migrate();
        return container;
    }

    private static DataSource dataSource() {
        final var dataSource = new PGSimpleDataSource();
        dataSource.setUrl(CONTAINER.getJdbcUrl());
        dataSource.setUser(CONTAINER.getUsername());
        dataSource.setPassword(CONTAINER.getPassword());
        return dataSource;
    }
}
