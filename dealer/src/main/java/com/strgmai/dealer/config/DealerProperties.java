package com.strgmai.dealer.config;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;

import com.strgmai.dealer.api.model.ServerType;
import com.strgmai.types.ClientName;
import com.strgmai.types.Priority;
import com.strgmai.types.ServerName;
import java.util.LinkedHashMap;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * DEALER's configuration; {@code evictionHistory} is how many eviction events {@code /metrics/state} keeps. No key has
 * a default, and a blank key stops DEALER at startup (#413). A request with an empty bearer key would match a blank
 * metrics key or client key. A blank DECK key would fail every call to its server. Each client's key is its own: two
 * clients with one key, or a client with the metrics key, stop DEALER too.
 */
@ConfigurationProperties("dealer")
public record DealerProperties(
        String metricsKey,
        Timers timers,
        Timeouts timeouts,
        int evictionHistory,
        List<ClientConfig> clients,
        List<DeckServerConfig> servers
) {
    public DealerProperties {
        if (metricsKey.isBlank()) {
            throw new IllegalArgumentException("dealer.metrics-key must not be blank");
        }
        // a request is served as the first client with its key, so a shared key would serve one client as another
        final var clientNamesByKey = clients.stream()
                .collect(groupingBy(
                        ClientConfig::key,
                        LinkedHashMap::new,
                        mapping(ClientConfig::name, toList())
                ));
        clientNamesByKey.values()
                .stream()
                .filter(namesOfOneKey -> namesOfOneKey.size() > 1)
                .findFirst()
                .ifPresent(namesOfOneKey -> {
                    final var clientNames = namesOfOneKey.stream()
                            .map(ClientName::toString)
                            .collect(joining(" and "));
                    throw new IllegalArgumentException(
                            "dealer.clients gives " + clientNames + " the same key"
                    );
                });
        clients.stream()
                .filter(clientConfig -> clientConfig.key().equals(metricsKey))
                .findFirst()
                .ifPresent(clientConfig -> {
                    throw new IllegalArgumentException(
                            "dealer.clients gives " + clientConfig.name() + " the metrics key"
                    );
                });
    }

    /**
     * A client: its API key, its priority (1–100) and whether it may use external servers (D79). Only this priority
     * decides evictions. A request's own priority only orders the client's requests (D59).
     */
    // TODO(#62): clients move to the database, and their DECK servers and model profiles replace externalRouting
    public record ClientConfig(
            ClientName name,
            String key,
            Priority priority,
            boolean externalRouting
    ) {
        public ClientConfig {
            // a list entry without its key binds it as null
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("dealer.clients has no key for " + name);
            }
        }
    }

    /**
     * A DECK server. The operator classifies it as local or external (D94). DEALER holds the server's DECK key. For an
     * external server, DEALER also holds the provider credential that it forwards in v0.5 (D104). DEALER reads the
     * credential from an environment variable.
     */
    public record DeckServerConfig(
            ServerName name,
            String url,
            ServerType egress,
            String key,
            @Nullable String providerCredentialEnv
    ) {
        public DeckServerConfig {
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("dealer.servers has no key for " + name);
            }
        }
    }

    /**
     * DEALER has the following timers:
     * <ul>
     * <li>{@code minLeaseSeconds} (M): how long a lease is ready before it can be evicted.</li>
     * <li>{@code idleSeconds} (N): how long a lease can be idle before it's released.</li>
     * <li>{@code readinessTimeoutSeconds}: how long a request waits for its lease to be ready.</li>
     * <li>{@code readinessPollMillis}: how often a waiting request asks DECK whether its lease is ready.</li>
     * <li>{@code tickMillis}: how often idle leases are released and the queue is dispatched.</li>
     * <li>{@code deckRefreshMillis}: how often DEALER refreshes every DECK server's model profiles.</li>
     * <li>{@code keepAliveSeconds}: how long a chat's stream may be silent before DEALER writes a keep-alive
     * comment.</li>
     * </ul>
     */
    public record Timers(
            int minLeaseSeconds,
            int idleSeconds,
            int readinessTimeoutSeconds,
            int readinessPollMillis,
            int tickMillis,
            int deckRefreshMillis,
            int keepAliveSeconds
    ) {}

    /**
     * DEALER's calls to DECK: the lease and model-profile calls ({@code deck*}), and a forwarded chat request
     * ({@code chat*}, #426). Once the answer to the chat request has started, {@code chatIdleSeconds} is how long the
     * answer may send nothing before DEALER closes it. {@code chatMaxMinutes} is the longest time the chat request may
     * take, and it also bounds the wait for the answer to start. Both timeouts are longer than DECK's own timeouts. So
     * if the inference server or provider behind DECK fails, DECK reports the failure before DEALER's timeout ends the
     * chat request.
     */
    public record Timeouts(
            int deckConnectSeconds,
            int deckReadSeconds,
            int chatConnectSeconds,
            int chatIdleSeconds,
            int chatMaxMinutes
    ) {}
}
