package com.strgmai.dealer.repository;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Points a Spring test's DEALER at {@link TestDatabase}'s PostgreSQL: {@code @Import(TestDatabaseConfiguration.class)}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabaseConfiguration {

    /** No destroy method: the container serves the whole test run, so a context that closes mustn't stop it. */
    @Bean(destroyMethod = "")
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return TestDatabase.container();
    }
}
