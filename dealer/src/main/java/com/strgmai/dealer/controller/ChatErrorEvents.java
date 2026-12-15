package com.strgmai.dealer.controller;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.mapper.DealerApiMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes a failure as the error event DEALER sends once a completion's stream has started (#116): the documented error
 * body, as the event's data, on one line. OpenAI's SDKs raise an error on such an event. Before the stream starts, the
 * same failures are error responses, from {@link ApiExceptionHandler}.
 */
@Component
public class ChatErrorEvents {
    private static final Logger log = LoggerFactory.getLogger(ChatErrorEvents.class);

    private final ObjectMapper mapper;

    public ChatErrorEvents(final ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** The error event for {@code failure}. */
    public byte[] errorEvent(final RuntimeException failure) {
        return ("data: " + errorBody(failure) + "\n\n").getBytes(UTF_8);
    }

    private String errorBody(final RuntimeException failure) {
        if (failure instanceof DeckErrorException deckError) {
            return deckErrorBody(deckError);
        }
        if (failure instanceof LeaseUnavailableException || failure instanceof DeckUnreachableException
                || failure instanceof DeckStreamFailedException) {
            return serverError(ApiExceptionHandler.message(failure));
        }
        log.error("Unhandled error in a chat stream", failure);
        return serverError("Internal server error");
    }

    /** DECK's own error body, on one line, or an error naming DECK's status when the body isn't one. */
    private String deckErrorBody(final DeckErrorException deckError) {
        try {
            final var deckErrorBody = mapper.readTree(deckError.deckErrorBody());
            if (deckErrorBody.path("error").isObject()) {
                return mapper.writeValueAsString(deckErrorBody);
            }
        } catch (JacksonException exception) {
            // the document says DECK's errors are JSON: this one breaks it, so the event names DECK's status instead
            log.warn(
                    "DECK's error body for status {} isn't JSON",
                    deckError.deckErrorStatus(),
                    exception
            );
        }
        return serverError("DECK error " + deckError.deckErrorStatus());
    }

    private String serverError(final String message) {
        return mapper.writeValueAsString(
                DealerApiMapper.errorResponse(message, "server_error", null)
        );
    }
}
