package com.strgmai.deck.model;

import org.jspecify.annotations.Nullable;

/**
 * One event of a chat completion streaming from the server behind DECK, as the adapter for the server's API hands it to
 * DECK (D405).
 * <ul>
 * <li>{@code text}: the event as DECK relays it to DEALER, in the chat format that DEALER and DECK share. That format
 * is OpenAI-compatible (D405). An adapter for a server that speaks another API writes its events in that format.</li>
 * <li>{@code kind}: what the event is.</li>
 * <li>{@code usage}: the tokens it reports, if any.</li>
 * <li>{@code contentChars}: the characters of completion text that it carries, for an estimate when the server reports
 * no usage.</li>
 * </ul>
 */
// TODO(#425): if DEALER and DECK get their own protocol, the event's text in that protocol rather than in OpenAI's
// format
public record UpstreamChatEvent(
        String text,
        Kind kind,
        @Nullable Usage usage,
        long contentChars
) {

    /** What an event of the completion is. */
    public enum Kind {
        /** A chunk of the completion, or any other event, such as a comment. */
        CHUNK,
        /** The completion succeeded, and the stream ends. */
        DONE,
        /** The completion failed, and the stream ends. */
        ERROR
    }

    /** The tokens that a completion used, as the server reported them. */
    public record Usage(long promptTokens, long cachedTokens, long completionTokens) {}
}
