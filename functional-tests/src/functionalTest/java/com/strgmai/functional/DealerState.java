package com.strgmai.functional;

import static java.lang.Thread.currentThread;
import static java.net.http.HttpClient.Version.HTTP_1_1;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What DEALER's and DECK's state reports say, read as JSON. */
final class DealerState {
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DealerState() {}

    /** DEALER's {@code /metrics/state}. */
    static JsonNode dealerState() {
        return get(
                DealerDeckStack.stack().dealer().resolve("/metrics/state"),
                DealerDeckStack.METRICS_KEY
        );
    }

    /** A session in DEALER's state report; a missing node if DEALER doesn't know it. */
    static JsonNode session(final String client, final String sessionId) {
        return dealerState().path("sessions").valueStream()
                .filter(session -> session.path("client").asString().equals(client) && session.path("session_id").asString().equals(sessionId))
                .findFirst()
                .orElse(JSON.missingNode());
    }

    /**
     * The leases that the OpenAI-compatible DECK holds for a session. The reference is written as DECK receives it:
     * DEALER escapes {@code %} and then {@code /} in the client's name (#566).
     */
    static long deckOpenAiLeasesOf(final String client, final String sessionId) {
        final var escapedClient = client.replace("%", "%25").replace("/", "%2F");
        final var sessionRef = escapedClient + "/" + sessionId;
        return get(
                DealerDeckStack.stack().deckOpenAi().resolve("/leases"),
                DealerDeckStack.DECK_OPENAI_KEY
        )
                .path("leases")
                .valueStream()
                .filter(lease -> lease.path("sessionRef").asString().equals(sessionRef))
                .count();
    }

    /**
     * Ends a lease on the OpenAI-compatible DECK directly, as DECK's own API or another router could. Returns DECK's
     * status.
     */
    static int releaseOnDeckOpenAi(final String leaseId) {
        final var request = HttpRequest.newBuilder(
                DealerDeckStack.stack().deckOpenAi().resolve("/leases/" + leaseId)
        )
                .header("Authorization", "Bearer " + DealerDeckStack.DECK_OPENAI_KEY)
                .DELETE()
                .build();
        try {
            return HTTP_CLIENT.send(request, BodyHandlers.discarding()).statusCode();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static JsonNode get(final URI uri, final String key) {
        final var request = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + key)
                .GET()
                .build();
        try {
            return JSON.readTree(HTTP_CLIENT.send(request, BodyHandlers.ofString()).body());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
