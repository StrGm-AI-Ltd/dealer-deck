package com.strgmai.deck.client.model;

/** The tokens that a chat completion used, as DECK reported them. */
public record ChatUsage(long promptTokens, long cachedTokens, long completionTokens) {}
