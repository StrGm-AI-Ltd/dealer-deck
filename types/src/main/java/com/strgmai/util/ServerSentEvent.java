package com.strgmai.util;

import java.util.List;

/**
 * One server-sent event, with the values of its {@code data} lines. Its {@code text} is the event as the stream sent
 * it, to relay unchanged. The text holds the event's lines, each ending in {@code \n}. Unless the stream ended first,
 * the text also holds the blank line that ends the event.
 */
public record ServerSentEvent(String text, List<String> data) {}
