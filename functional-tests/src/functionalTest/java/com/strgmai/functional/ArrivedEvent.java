package com.strgmai.functional;

import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One server-sent event as the client got it: its data lines (joined), whether it was only a comment (DEALER's
 * keep-alive), and when it arrived, measured from the moment the request was sent.
 */
record ArrivedEvent(String data, boolean keepAlive, Duration arrivedAfter) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** {@code data: [DONE]}: the completion succeeded. */
    boolean done() {
        return data.equals("[DONE]");
    }

    /** A JSON chunk: a part of the completion, its usage, or an error. */
    boolean chunk() {
        return data.startsWith("{");
    }

    JsonNode json() {
        return JSON.readTree(data);
    }

    /** {@code data: {"error": ...}}: the completion failed. */
    boolean error() {
        return chunk() && json().path("error").isObject();
    }

    /** The chunk that reports usage and carries no choices. */
    boolean usageOnly() {
        return chunk() && json().path("usage").isObject() && json().path("choices").isEmpty();
    }
}
