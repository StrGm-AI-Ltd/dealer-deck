package com.strgmai.deck.local.config;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toCollection;

import com.strgmai.deck.model.Engine;
import com.strgmai.types.InferenceServerAddress;
import java.net.URI;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * How the LOCAL server works with its workers' programs.
 *
 * @param workerConnectTimeout how long to wait for a worker's program to accept a connection
 * @param workerReadTimeout how long to wait for its answer; none of its calls waits for a model to load
 * @param readinessInterval how often a starting instance, or a stopping one, is asked about
 * @param loadTimeout how long an instance may take to load before its start fails
 * @param stopTimeout how long a stopping instance may take to free its memory
 * @param chatIdleTimeout how long a chat's answer from a board's inference server may send nothing, once it has started,
 *        before it's cut off (#426)
 * @param chatMaxDuration the most a chat with a board's inference server may take, from its request to its answer's end;
 *        it also bounds the wait for the answer to start
 * @param reconcileInterval how long after one reconciliation with the boards the next one starts; scheduling reads it
 *        from its key, {@code deck.local.reconcile-interval}, so it's bound here to be checked when the server starts
 * @param reportRetention how long a worker's last report of its engines and model files keeps counting for the offer
 *        once its readings fail, from its last reading that worked; then the profiles it holds stop counting it until
 *        it reports again (D419)
 * @param splitOverhead the memory a model split over several workers needs on top of its own, for each worker past the
 *        first (D409): an estimate, to measure on the boards
 * @param inferenceServerEndpoints for each engine, where its inference servers' chats are: a template with
 *        {@value #ADDRESS_PLACEHOLDER}, which becomes the address a worker reports for an instance, e.g.
 *        {@code http://{address}/v1}. Its scheme and path are the deployment's: nothing in the code assumes HTTP, or
 *        the engine's paths. Every engine needs one, checked when the server starts.
 */
@ConfigurationProperties("deck.local")
public record LocalProperties(
        Duration workerConnectTimeout,
        Duration workerReadTimeout,
        Duration readinessInterval,
        Duration loadTimeout,
        Duration stopTimeout,
        Duration chatIdleTimeout,
        Duration chatMaxDuration,
        Duration reconcileInterval,
        Duration reportRetention,
        DataSize splitOverhead,
        Map<Engine, String> inferenceServerEndpoints
) {
    /** The part of an endpoint's template that becomes an instance's address. */
    public static final String ADDRESS_PLACEHOLDER = "{address}";

    public LocalProperties {
        if (!reportRetention.isPositive()) {
            throw new IllegalArgumentException(
                    "deck.local.report-retention must be positive, not " + reportRetention
            );
        }
        if (splitOverhead.toBytes() <= 0) {
            throw new IllegalArgumentException("deck.local.split-overhead must be positive, not " + splitOverhead);
        }
        final var endpoints = Map.copyOf(inferenceServerEndpoints);
        final var enginesWithoutEndpoint = EnumSet.allOf(Engine.class).stream()
                .filter(engine -> !endpoints.containsKey(engine))
                .collect(toCollection(() -> EnumSet.noneOf(Engine.class)));
        if (!enginesWithoutEndpoint.isEmpty()) {
            throw new IllegalArgumentException(
                    "deck.local.inference-server-endpoints has none for " + enginesWithoutEndpoint
            );
        }
        endpoints.forEach((engine, template) -> {
            if (!template.contains(ADDRESS_PLACEHOLDER)) {
                throw new IllegalArgumentException(
                        "deck.local.inference-server-endpoints.%s has no %s"
                                .formatted(engine, ADDRESS_PLACEHOLDER)
                );
            }
            // a template that can't become a URI fails now, rather than at the first chat
            URI.create(template.replace(ADDRESS_PLACEHOLDER, "192.0.2.1:1"));
        });
        inferenceServerEndpoints = endpoints;
    }

    /** Where the chats of {@code engine}'s inference server at {@code address} are. */
    public URI inferenceServerEndpoint(
            final Engine engine,
            final InferenceServerAddress address
    ) {
        final var template = requireNonNull(
                inferenceServerEndpoints.get(engine),
                "every engine has an endpoint, checked when the server starts"
        );
        return URI.create(template.replace(ADDRESS_PLACEHOLDER, address.toString()));
    }
}
