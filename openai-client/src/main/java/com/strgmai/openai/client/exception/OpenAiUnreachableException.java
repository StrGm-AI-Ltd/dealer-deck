package com.strgmai.openai.client.exception;

/** An OpenAI-compatible server couldn't be reached: the connection was refused, failed or timed out. */
public class OpenAiUnreachableException extends RuntimeException {
    public OpenAiUnreachableException(final String message) {
        super(message);
    }
}
