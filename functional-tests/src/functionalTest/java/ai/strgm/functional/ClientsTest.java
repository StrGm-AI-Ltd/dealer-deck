package ai.strgm.functional;

import static ai.strgm.functional.DealerDeckStack.ADMIN_KEY;
import static ai.strgm.functional.DealerDeckStack.FAKE;
import static ai.strgm.functional.DealerDeckStack.STREAM_MODEL;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The client management API, end to end: a client the operator creates through it chats with the key it's issued, and
 * is refused once the operator disables it. DEALER keeps the client in its PostgreSQL.
 */
class ClientsTest extends FunctionalTest {
    private static final String STREAM_PROFILE = FAKE + "/" + STREAM_MODEL;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();

    @Test
    void aClientCreatedThroughTheApiChatsWithItsKeyAndIsRefusedOnceDisabled() throws Exception {
        ProviderStubs.streams(STREAM_MODEL, 3, Duration.ofMillis(100));
        final var name = "agent-" + randomUUID().toString().substring(0, 8);
        final var created = admin("POST", "/admin/clients", "{\"name\":\"" + name + "\",\"priority\":60}");
        assertThat(created.statusCode()).isEqualTo(201);
        final var apiKey = JSON.readTree(created.body()).path("api_key").asString();

        try (var chat = Chats.open(apiKey, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            assertThat(chat.remainingDataEvents()).isNotEmpty();
        }

        assertThat(admin("PATCH", "/admin/clients/" + name, "{\"state\":\"disabled\"}").statusCode()).isEqualTo(200);
        try (var chat = Chats.open(apiKey, newSessionId(), STREAM_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(401);
        }
    }

    /** A request to DEALER's client management API, with its admin key. */
    private static HttpResponse<String> admin(
            final String method,
            final String path,
            final String body
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder(DealerDeckStack.stack().dealer().resolve(path))
                // the wire format this test checks
                .header("Authorization", "Bearer " + ADMIN_KEY)
                .header("Content-Type", "application/json")
                .method(method, BodyPublishers.ofString(body))
                .build();
        return HTTP_CLIENT.send(request, BodyHandlers.ofString());
    }
}
