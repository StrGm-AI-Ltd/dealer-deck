package ai.strgm.deck.openai.config;

import ai.strgm.deck.api.model.Implementation;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The OpenAI-compatible provider behind this server. {@code provider}: its name, e.g. {@code nebius} or
 * {@code omlx}; {@code implementation}: what the server reports, {@code external} for a cloud provider or
 * {@code local} for the operator's own hardware; and the timeouts of a chat request to the provider, whose time limit
 * covers its whole stream. The server's profiles are in its database.
 */
@ConfigurationProperties("deck.upstream")
public record UpstreamProperties(
        String provider,
        Implementation implementation,
        String baseUrl,
        int connectTimeoutSeconds,
        int requestTimeoutMinutes
) {}
