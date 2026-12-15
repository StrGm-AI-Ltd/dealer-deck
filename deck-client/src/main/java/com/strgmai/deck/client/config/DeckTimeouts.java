package com.strgmai.deck.client.config;

import java.time.Duration;

/**
 * How long to wait for a DECK server (#426).
 * <ul>
 * <li>{@code connect}, {@code read}: to connect and to read, for the lease, profile and state calls.</li>
 * <li>{@code chatConnect}: to connect, for a chat completion.</li>
 * <li>{@code chatIdle}: how long a chat completion's answer may send nothing, once it has started, before it's cut off.
 * Longer than DECK's own idle timeout towards the server behind it, so DECK reports that server's silence first.</li>
 * <li>{@code chatMaxDuration}: the most a chat completion may take, from its request to its answer's end, however busy
 * it is. It also bounds the wait for the answer to start, which waits for the prompt's processing, and is longer than
 * DECK's own cap.</li>
 * </ul>
 */
public record DeckTimeouts(
        Duration connect,
        Duration read,
        Duration chatConnect,
        Duration chatIdle,
        Duration chatMaxDuration
) {}
