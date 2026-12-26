package com.strgmai.deck.client.model;

import org.jspecify.annotations.Nullable;

/**
 * One server-sent event of a chat completion.
 * <ul>
 * <li>{@code text}: the event as DECK sent it, to relay unchanged. It holds the event's lines, each ending in
 * {@code \n}. Then comes the blank line that ends the event, unless the stream ended first. The one exception: a line
 * that starts with {@code : dealer-} is dropped, because only DEALER may write such a comment (D431).</li>
 * <li>{@code kind}: what the event is.</li>
 * <li>{@code usage}: the tokens that it reports, if any.</li>
 * </ul>
 */
public record DeckChatEvent(String text, Kind kind, @Nullable ChatUsage usage) {

    /** What an event of a chat completion is. */
    public enum Kind {
        /** A chunk of the completion, or any other event, such as a comment. */
        CHUNK,
        /**
         * A chunk that reports usage and carries no choices: the chunk that a client gets only when it asks for usage
         * ({@code stream_options.include_usage}).
         */
        USAGE_ONLY,
        /** {@code data: [DONE]}: the completion succeeded, and the stream ends. */
        DONE,
        /**
         * An error ({@code data: {"error": ...}}): the completion failed, and the stream ends without {@code [DONE]}.
         */
        ERROR
    }
}
