package ai.strgm.deck.openai.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import tools.jackson.databind.json.JsonMapper;

/** Provider streams for the tests, whose constructor is the client's own. */
public final class ProviderChatStreams {
    public static final String PROVIDER_LABEL = "Provider nebius";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ProviderChatStreams() {}

    /** A stream that sends {@code events}, then ends. */
    public static ProviderChatStream of(final String events) {
        return new ProviderChatStream(new ByteArrayInputStream(events.getBytes(UTF_8)), JSON, PROVIDER_LABEL);
    }

    /** A stream that sends {@code events}, then breaks off. */
    public static ProviderChatStream breakingAfter(final String events) {
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        return new ProviderChatStream(new SequenceInputStream(new ByteArrayInputStream(events.getBytes(UTF_8)), broken), JSON, PROVIDER_LABEL);
    }
}
