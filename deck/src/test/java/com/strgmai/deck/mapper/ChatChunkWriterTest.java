package com.strgmai.deck.mapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ModelName;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** A completion DECK produces itself, written in the OpenAI streaming format, each event flushed as it's written. */
class ChatChunkWriterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant CREATED_AT = Instant.ofEpochSecond(1795545071);

    private final FlushCountingStream out = new FlushCountingStream();
    private final ChatChunkWriter writer = new ChatChunkWriter(
            out,
            JSON,
            "chatcmpl-lease-1",
            CREATED_AT,
            new ModelName("stub/small-a")
    );

    @Test
    void aCompletionIsItsChunksItsFinishItsUsageAndDone() throws IOException {
        writer.writeContent("Here ", true);
        writer.writeContent("is", false);
        writer.writeFinish("stop");
        writer.writeUsage(10, 4, 2);
        writer.writeDone();
        final var prefix = "{\"id\":\"chatcmpl-lease-1\",\"object\":\"chat.completion.chunk\",\"created\":1795545071,\"model\":\"stub/small-a\",";
        assertThat(out.toString(UTF_8)).isEqualTo(
                "data: " + prefix + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Here \"},\"finish_reason\":null}]}\n\n"
                + "data: " + prefix + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"is\"},\"finish_reason\":null}]}\n\n"
                + "data: " + prefix + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: " + prefix + "\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n"
                + "data: [DONE]\n\n");
        assertThat(out.flushes).isEqualTo(5);
    }

    /** Counts its flushes: each event must leave at once, not when a buffer fills (#115). */
    private static final class FlushCountingStream extends ByteArrayOutputStream {
        private int flushes;

        @Override
        public void flush() {
            flushes++;
        }
    }
}
