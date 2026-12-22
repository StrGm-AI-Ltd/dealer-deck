package com.strgmai.deck.repository;

import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Points a Spring test's DECK server at {@link TestDatabase}'s PostgreSQL:
 * {@code @Import(TestDatabaseConfiguration.class)}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabaseConfiguration {
    /**
     * The shared container's connection, not the container itself. Spring Boot stops a container bean when its context
     * closes, whatever its destroy method is. But the container must serve the whole test run (#134).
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
