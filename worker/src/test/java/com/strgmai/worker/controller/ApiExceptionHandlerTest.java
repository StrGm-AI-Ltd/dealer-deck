package com.strgmai.worker.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.worker.api.model.ErrorResponse;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** An unexpected failure is a 500 that leaks none of its details; a refused request is a warning in the log. */
@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerTest {
    @Test
    void aRefusedStartIsAWarningWithItsReason(final CapturedOutput output) {
        final var response = new ApiExceptionHandler()
                .handle(
                        new InvalidInstanceStartException(
                                "This worker isn't configured to run qwen5",
                                "model"
                        )
                );

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(output.getOut())
                .contains("WARN")
                .contains("Refused a start request: This worker isn't configured to run qwen5");
    }

    @Test
    void anUnexpectedFailureIsA500WithoutItsDetails() {
        final var response = new ApiExceptionHandler()
                .handle(new IllegalStateException("/var/lib/deck-worker is full"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isInstanceOfSatisfying(ErrorResponse.class, body -> {
            assertThat(body.getError().getMessage()).isEqualTo("Internal server error");
            assertThat(body.getError().getType()).isEqualTo("server_error");
        });
    }
}
