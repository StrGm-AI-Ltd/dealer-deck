package com.strgmai.openai.client;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.types.ModelName;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import tools.jackson.databind.json.JsonMapper;

/** Streams for tests, in the client's package so they can use its stream's own constructor. */
public final class OpenAiChatStreams {
    public static final String SERVER_LABEL = "Provider nebius";
    /** The name that the model is served under, which the chunks carry instead of the server's own name. */
    public static final ModelName SERVED_MODEL_NAME = new ModelName("Qwen3-30B");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private OpenAiChatStreams() {}

    /** A stream that sends {@code events}, then ends. */
    public static OpenAiChatStream of(final String events) {
        return new OpenAiChatStream(
                new ByteArrayInputStream(events.getBytes(UTF_8)),
                JSON,
                SERVER_LABEL,
                SERVED_MODEL_NAME
        );
    }

    /** A stream that sends {@code events}, then ends, and runs {@code onClose} when it's closed. */
    public static OpenAiChatStream of(
            final String events,
            final Runnable onClose
    ) {
        final InputStream closing = new ByteArrayInputStream(events.getBytes(UTF_8)) {
            @Override
            public void close() {
                onClose.run();
            }
        };
        return new OpenAiChatStream(closing, JSON, SERVER_LABEL, SERVED_MODEL_NAME);
    }

    /** A stream that sends {@code events}, then breaks off. */
    public static OpenAiChatStream breakingAfter(final String events) {
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        return new OpenAiChatStream(
                new SequenceInputStream(new ByteArrayInputStream(events.getBytes(UTF_8)), broken),
                JSON,
                SERVER_LABEL,
                SERVED_MODEL_NAME
        );
    }
}
