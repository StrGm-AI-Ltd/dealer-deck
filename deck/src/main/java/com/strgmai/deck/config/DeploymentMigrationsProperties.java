package com.strgmai.deck.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where the deployment's own migrations are, such as {@code filesystem:/etc/deck/migrations}. None by default. The
 * migrations insert the server's settings, and later its profiles and prices.
 */
@ConfigurationProperties("deck.deployment-migrations")
public record DeploymentMigrationsProperties(@DefaultValue List<String> locations) {}
