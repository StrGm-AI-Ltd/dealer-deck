package com.strgmai.worker.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.worker.api.model.ErrorResponse;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import com.strgmai.worker.exception.ModelFilesMissingException;
import java.nio.file.Path;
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

    /** A main start without its model files is a warning too, and a 409 with a code that a client acts on. */
    @Test
    void aStartWithoutTheModelsFilesIsAWarningAndAConflictWithItsCode(final CapturedOutput output) {
        final var response = new ApiExceptionHandler().handle(new ModelFilesMissingException(
                new WorkerModelName("qwen4-35b-a3b"),
                Path.of("/models/qwen4-35b-a3b-00002-of-00002.gguf")
        ));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).isInstanceOfSatisfying(ErrorResponse.class, body -> {
            assertThat(body.getError().getCode()).isEqualTo("model_files_missing");
            assertThat(body.getError().getParam()).isEqualTo("model");
        });
        assertThat(output.getOut())
                .contains("WARN")
                .contains("Refused a start request: Model qwen4-35b-a3b's file isn't on this worker: "
                        + "/models/qwen4-35b-a3b-00002-of-00002.gguf "
                        + "is missing");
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
