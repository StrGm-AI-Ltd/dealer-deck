package com.strgmai.openai.client.model;

import org.jspecify.annotations.Nullable;

/**
 * One server-sent event of an OpenAI-compatible server's chat completion.
 * <ul>
 * <li>{@code text}: the event to relay, as the server sent it. Only one thing changes: its chunks name the model by the
 * name that it's served under.</li>
 * <li>{@code kind}: what the event is.</li>
 * <li>{@code usage}: the tokens that it reports, if any.</li>
 * <li>{@code contentChars}: the characters of completion text that its choices carry. They're used for an estimate when
 * the server reports no usage.</li>
 * </ul>
 */
public record OpenAiChatEvent(
        String text,
        Kind kind,
        @Nullable OpenAiUsage usage,
        long contentChars
) {

    /** What an event of the completion is. */
    public enum Kind {
        /** A chunk of the completion, or any other event, such as a comment. */
        CHUNK,
        /** {@code data: [DONE]}: the completion succeeded, and the stream ends. */
        DONE,
        /**
         * An error ({@code data: {"error": ...}}): the completion failed, and the stream ends without {@code [DONE]}.
         */
        ERROR
    }
}
