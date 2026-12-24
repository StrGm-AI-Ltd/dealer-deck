package com.strgmai.functional;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Swagger UI's own requests need no key (#530). Its entry redirects to its page. The page reads springdoc's settings,
 * then DEALER's and the stub's documents. Only the running jars have springdoc and Swagger UI.
 */
class SwaggerUiTest extends FunctionalTest {
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();

    private static int statusOf(final URI uri) throws Exception {
        final var request = HttpRequest.newBuilder(uri).GET().build();
        return HTTP_CLIENT.send(request, BodyHandlers.discarding()).statusCode();
    }

    @Test
    void swaggerUiOpensWithoutAKey() {
        final var expectedStatuses = Map.of(
                "/swagger-ui.html", 302,
                "/swagger-ui/index.html", 200,
                "/v3/api-docs/swagger-config", 200,
                "/openapi/dealer.yaml", 200
        );
        assertThat(expectedStatuses.entrySet()).allSatisfy(expectedStatus -> {
            final var path = expectedStatus.getKey();
            final var deckPath = path.replace("dealer.yaml", "deck.yaml");
            assertThat(statusOf(STACK.dealer().resolve(path)))
                    .as("DEALER " + path)
                    .isEqualTo(expectedStatus.getValue());
            assertThat(statusOf(STACK.deckStub().resolve(deckPath)))
                    .as("the stub " + deckPath)
                    .isEqualTo(expectedStatus.getValue());
        });
    }
}
