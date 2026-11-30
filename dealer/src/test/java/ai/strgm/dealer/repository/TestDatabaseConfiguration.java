package ai.strgm.dealer.repository;

import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Points a Spring test's DEALER at {@link TestDatabase}'s PostgreSQL: {@code @Import(TestDatabaseConfiguration.class)}. */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabaseConfiguration {

    /**
     * The shared container's connection, not the container itself: Spring Boot stops a container bean when its context
     * closes ({@code TestcontainersLifecycleBeanPostProcessor}), whatever its destroy method, and the container serves
     * the whole test run, including the tests that run after a context has closed.
     */
    @Bean
    JdbcConnectionDetails testDatabase() {
        final var container = TestDatabase.container();
        return new JdbcConnectionDetails() {
            @Override
            public String getUsername() {
                return container.getUsername();
            }

            @Override
            public String getPassword() {
                return container.getPassword();
            }

            @Override
            public String getJdbcUrl() {
                return container.getJdbcUrl();
            }
        };
    }
}
