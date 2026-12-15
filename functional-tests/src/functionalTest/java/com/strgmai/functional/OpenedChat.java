package com.strgmai.functional;

import static java.lang.System.nanoTime;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A chat completion's response, read the way a client reads it, event by event. Closing it drops the connection, as a
 * client that goes away does.
 */
final class OpenedChat implements AutoCloseable {
    private static final String DATA_LINE_PREFIX = "data:";

    private final HttpClient httpClient;
    private final HttpResponse<InputStream> response;
    private final BufferedReader body;
    private final long sentAtNanos;

    OpenedChat(
            final HttpClient httpClient,
            final HttpResponse<InputStream> response,
            final long sentAtNanos
    ) {
        this.httpClient = httpClient;
        this.response = response;
        this.body = new BufferedReader(new InputStreamReader(response.body(), UTF_8));
        this.sentAtNanos = sentAtNanos;
    }

    int status() {
        return response.statusCode();
    }

    @Nullable String header(final String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    /** The next event, or null once the stream has ended. */
    @Nullable ArrivedEvent nextEvent() throws IOException {
        final List<String> data = new ArrayList<>();
        boolean sawLine = false;
        String line;
        while ((line = body.readLine()) != null) {
            if (line.isEmpty()) {
                if (sawLine) {
                    return arrived(data);
                }
                continue;
            }
            sawLine = true;
            if (line.startsWith(DATA_LINE_PREFIX)) {
                data.add(line.substring(DATA_LINE_PREFIX.length()).trim());
            }
        }
        return sawLine ? arrived(data) : null;
    }

    /** The next event that carries data, skipping keep-alive comments; null once the stream has ended. */
    @Nullable ArrivedEvent nextDataEvent() throws IOException {
        ArrivedEvent event;
        while ((event = nextEvent()) != null) {
            if (!event.keepAlive()) {
                return event;
            }
        }
        return null;
    }

    /** Every event left, until the stream ends. */
    List<ArrivedEvent> remainingEvents() throws IOException {
        final List<ArrivedEvent> events = new ArrayList<>();
        ArrivedEvent event;
        while ((event = nextEvent()) != null) {
            events.add(event);
        }
        return events;
    }

    /** Every event left that carries data, skipping keep-alive comments. */
    List<ArrivedEvent> remainingDataEvents() throws IOException {
        return remainingEvents().stream()
                .filter(event -> !event.keepAlive())
                .toList();
    }

    /** The rest of the body as text: an error response's JSON. */
    String remainingBody() throws IOException {
        final var text = new StringBuilder();
        String line;
        while ((line = body.readLine()) != null) {
            text.append(line).append('\n');
        }
        return text.toString();
    }

    private ArrivedEvent arrived(final List<String> data) {
        return new ArrivedEvent(
                String.join("\n", data),
                data.isEmpty(),
                Duration.ofNanos(nanoTime() - sentAtNanos)
        );
    }

    /** Drops the connection, as a client that goes away does. */
    @Override
    public void close() {
        httpClient.shutdownNow();
    }
}
