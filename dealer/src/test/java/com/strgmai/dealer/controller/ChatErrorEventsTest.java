package com.strgmai.dealer.controller;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.dealer.exception.DeckContractBrokenException;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import java.net.ConnectException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/**
 * A failure after a stream has started, as the error event that DEALER writes: the documented body, on one line (#116).
 */
@ExtendWith(OutputCaptureExtension.class)
class ChatErrorEventsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ChatErrorEvents chatErrorEvents = new ChatErrorEvents(JSON);

    private String errorEvent(final RuntimeException failure) {
        return new String(chatErrorEvents.errorEvent(failure), UTF_8);
    }

    private static String serverError(final String message) {
        return "data: {\"error\":{\"message\":\"" + message + "\",\"type\":\"server_error\",\"code\":null,\"param\":null}}\n\n";
    }

    /** DECK's error body is forwarded on one line, as an event's data must be. */
    @Test
    void decksOwnErrorBodyIsPassedOnOnOneLine() {
        final var deckErrorBody = "{\n  \"error\": {\"message\": \"Provider nebius error 500\", \"type\": \"upstream_error\"}\n}";
        assertThat(errorEvent(new DeckErrorException(503, deckErrorBody)))
                .isEqualTo("data: {\"error\":{\"message\":\"Provider nebius error 500\",\"type\":\"upstream_error\"}}\n\n");
    }

    /**
     * When a body isn't DECK's documented error, the event names DECK's status. When a body isn't JSON at all, DEALER
     * logs a warning that the body isn't JSON, with the parser's exception.
     */
    @Test
    void aDeckBodyThatIsntAnErrorIsNamedByDecksStatus(final CapturedOutput output) {
        assertThat(errorEvent(new DeckErrorException(500, "{\"message\": \"no error object\"}")))
                .isEqualTo(serverError("DECK error 500"));
        assertThat(output.getOut()).doesNotContain("isn't JSON");
        assertThat(errorEvent(new DeckErrorException(503, "<html>Bad gateway</html>")))
                .isEqualTo(serverError("DECK error 503"));
        assertThat(output.getOut())
                .contains("DECK's error body for status 503 isn't JSON")
                .contains("Unexpected character ('<'");
    }

    @Test
    void dealersOwnFailuresAreServerErrorsWithTheirMessage() {
        assertThat(errorEvent(new LeaseUnavailableException("Lease lease-1 never became ready")))
                .isEqualTo(serverError("Lease lease-1 never became ready"));
        assertThat(
                errorEvent(
                        new DeckUnreachableException(
                                "DECK server stub unreachable",
                                new ConnectException("Connection refused")
                        )
                )
        )
                .isEqualTo(serverError("DECK server stub unreachable"));
        assertThat(errorEvent(new DeckStreamFailedException("DECK server stub's stream broke off")))
                .isEqualTo(serverError("DECK server stub's stream broke off"));
    }

    /**
     * DECK answered outside deck.yaml after the stream started: a server error with its message, and a warning for the
     * operator (#211).
     */
    @Test
    void anAnswerOutsideDeckYamlIsAServerErrorAndAWarning(final CapturedOutput output) {
        final var message = "DECK server stub answered outside deck.yaml";
        final var failure = new DeckContractBrokenException(
                message,
                new IllegalStateException("frozen")
        );
        assertThat(errorEvent(failure)).isEqualTo(serverError(message));
        assertThat(output.getOut())
                .contains("Sending an error event: " + message)
                .doesNotContain("Unhandled error");
    }

    @Test
    void anythingElseIsAnInternalErrorWithoutItsDetails() {
        assertThat(errorEvent(new IllegalStateException("secret details")))
                .isEqualTo(serverError("Internal server error"));
    }
}
