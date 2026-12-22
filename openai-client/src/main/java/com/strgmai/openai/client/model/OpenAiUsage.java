package com.strgmai.openai.client.model;

/** The tokens that a chat completion used, as the server reported them. */
public record OpenAiUsage(long promptTokens, long cachedTokens, long completionTokens) {}
