package com.strgmai.openai.client.exception;

/** An OpenAI-compatible server's stream of events broke off before it ended. */
public class OpenAiStreamBrokeOffException extends RuntimeException {
    public OpenAiStreamBrokeOffException(
            final String message,
            final Throwable cause
    ) {
        super(message, cause);
    }
}
