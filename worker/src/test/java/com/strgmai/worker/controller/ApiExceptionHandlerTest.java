package com.strgmai.worker.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.worker.api.model.ErrorResponse;
import org.junit.jupiter.api.Test;

/** An unexpected failure is a 500 that leaks none of its details. */
class ApiExceptionHandlerTest {
    @Test
    void anUnexpectedFailureIsA500WithoutItsDetails() {
        final var response = new ApiExceptionHandler().handle(new IllegalStateException("/var/lib/deck-worker is full"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isInstanceOfSatisfying(ErrorResponse.class, body -> {
            assertThat(body.getError().getMessage()).isEqualTo("Internal server error");
            assertThat(body.getError().getType()).isEqualTo("server_error");
        });
    }
}
