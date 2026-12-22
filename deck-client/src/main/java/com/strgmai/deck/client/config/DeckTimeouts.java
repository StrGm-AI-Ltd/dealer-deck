package com.strgmai.deck.client.config;

import java.time.Duration;

/**
 * How long to wait for a DECK server (#426).
 * <ul>
 * <li>{@code connect}, {@code read}: to connect and to read, for the lease, profile and state calls.</li>
 * <li>{@code chatConnect}: to connect, for a chat completion.</li>
 * <li>{@code chatIdle}: once a chat completion's answer has started, how long it may send nothing before it's cut off.
 * It's longer than DECK's own idle timeout towards the server behind DECK, so DECK reports that server's silence
 * first.</li>
 * <li>{@code chatMaxDuration}: the longest time that a chat completion may take, even while the answer keeps sending.
 * It's measured from the request to the end of the answer. It also bounds the wait for the answer to start, and that
 * wait includes the prompt's processing. It's longer than DECK's own cap.</li>
 * </ul>
 */
public record DeckTimeouts(
        Duration connect,
        Duration read,
        Duration chatConnect,
        Duration chatIdle,
        Duration chatMaxDuration
) {}
