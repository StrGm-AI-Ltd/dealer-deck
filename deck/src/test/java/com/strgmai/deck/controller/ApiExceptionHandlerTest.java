package com.strgmai.deck.controller;

import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.RATE_LIMITED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.TEXT_PLAIN;

import com.strgmai.deck.api.model.ErrorResponse;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamStreamFailedException;
import com.strgmai.deck.exception.UpstreamConfigurationException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.TypeMismatchException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The handler's answers to Spring MVC's own errors that DECK's current API can't raise over HTTP. The API has no
 * constrained parameters, and no required parameters or headers. These errors still get the documented body, so a
 * future endpoint gets it too.
 */
@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ApiExceptionHandler handler = new ApiExceptionHandler();
    private final ServletWebRequest webRequest = new ServletWebRequest(
            new MockHttpServletRequest()
    );

    /** A bean whose one field breaks a constraint, for a real ConstraintViolation. */
    private record Bounded(@Min(1) int leases) {}

    /** A body whose first item has a wrong type, for Jackson's path into an array. */
    private record Items(List<Integer> values) {}

    @SuppressWarnings("unused")
    private void handlerMethod(final String leaseId) {
    }

    private static MethodParameter leaseIdParameter() throws NoSuchMethodException {
        return new MethodParameter(
                ApiExceptionHandlerTest.class.getDeclaredMethod("handlerMethod", String.class),
                0
        );
    }

    private static ErrorResponse errorBody(final ResponseEntity<Object> response) {
        assertThat(response.getBody()).isInstanceOf(ErrorResponse.class);
        return (ErrorResponse) response.getBody();
    }

    @Test
    void aConstraintViolationNamesTheParameter() {
        try (var validatorFactory = Validation.buildDefaultValidatorFactory()) {
            final var violations = validatorFactory.getValidator().validate(new Bounded(0));
            final var response = handler.handle(
                    new ConstraintViolationException("leases: must be at least 1", violations)
            );
            assertThat(response.getStatusCode()).isEqualTo(BAD_REQUEST);
            assertThat(errorBody(response).getError().getParam()).isEqualTo("leases");
        }
    }

    @Test
    void aTypeMismatchNamesTheParameter() throws Exception {
        final var mismatch = new MethodArgumentTypeMismatchException(
                "x",
                Integer.class,
                "priority",
                leaseIdParameter(),
                null
        );
        final var methodArgument = handler.handleTypeMismatch(
                mismatch,
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(methodArgument).getError().getParam()).isEqualTo("priority");
        assertThat(errorBody(methodArgument).getError().getMessage())
                .isEqualTo("Invalid value for priority: x");
        final var property = handler.handleTypeMismatch(
                new TypeMismatchException("x", Integer.class),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(property).getError().getType()).isEqualTo("invalid_request_error");
    }

    @Test
    void aMissingParameterOrHeaderIsNamed() throws Exception {
        final var parameter = handler.handleMissingServletRequestParameter(
                new MissingServletRequestParameterException("profileId", "String"),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(parameter).getError().getParam()).isEqualTo("profileId");
        final var header = handler.handleServletRequestBindingException(
                new MissingRequestHeaderException("X-Lease-Id", leaseIdParameter()),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(header).getError().getMessage())
                .isEqualTo("Missing required header X-Lease-Id");
        final var binding = handler.handleServletRequestBindingException(
                new ServletRequestBindingException("Bad binding"),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(binding).getError().getMessage()).isEqualTo("Bad binding");
    }

    /** Jackson's path into the body names the field, and names an array's item by its index. */
    @Test
    void aBodyItemOfTheWrongTypeIsNamedByItsPath() {
        JacksonException mismatch = null;
        try {
            JSON.readValue("{\"values\": [\"one\", 2]}", Items.class);
        } catch (JacksonException exception) {
            mismatch = exception;
        }
        assertThat(mismatch).isNotNull();
        final var response = handler.handleHttpMessageNotReadable(
                new HttpMessageNotReadableException(
                        "unreadable",
                        mismatch,
                        new MockHttpInputMessage(new byte[0])
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(response).getError().getParam()).isEqualTo("values[0]");
    }

    @Test
    void aMismatchWithoutAPathSaysSoWithoutAParam() {
        JacksonException withoutPath = null;
        try {
            JSON.readValue("\"not an object\"", Items.class);
        } catch (JacksonException exception) {
            withoutPath = exception;
        }
        assertThat(withoutPath).isNotNull();
        final var response = handler.handleHttpMessageNotReadable(
                new HttpMessageNotReadableException(
                        "unreadable",
                        withoutPath,
                        new MockHttpInputMessage(new byte[0])
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(response).getError().getMessage())
                .isEqualTo("The request body doesn't match the expected schema");
        assertThat(errorBody(response).getError().getParam()).isNull();
    }

    /** Spring's other errors keep their own detail, or fall back to the status's reason. */
    @Test
    void anotherSpringErrorKeepsItsDetailOrItsReason() {
        final var withDetail = handler.handleExceptionInternal(
                new HttpMediaTypeNotSupportedException(TEXT_PLAIN, List.of(APPLICATION_JSON)),
                null,
                new HttpHeaders(),
                UNSUPPORTED_MEDIA_TYPE,
                webRequest
        );
        assertThat(errorBody(withDetail).getError().getMessage())
                .startsWith("Content-Type 'text/plain' is not supported");
        final var withoutDetail = handler.handleExceptionInternal(
                new IOException("broken"),
                null,
                new HttpHeaders(),
                SERVICE_UNAVAILABLE,
                webRequest
        );
        assertThat(errorBody(withoutDetail).getError().getMessage())
                .isEqualTo("Service Unavailable");
        assertThat(errorBody(withoutDetail).getError().getType()).isEqualTo("server_error");
    }

    /** Once a stream has sent its status, a failure can't become an error body. The handler writes no error body. */
    @Test
    void aFailureAfterTheResponseWasCommittedWritesNoBody() throws IOException {
        final var response = new MockHttpServletResponse();
        response.flushBuffer();
        assertThat(handler.handle(new IllegalStateException("broken"), response)).isNull();
    }

    /**
     * An operator learns from DECK's log that the server behind DECK failed. The log shows the failure's message, never
     * its error body.
     */
    @Test
    void anUpstreamServersFailuresAreLoggedWithoutItsErrorBody(final CapturedOutput output) {
        final var unreachable = "Inference server on worker board-1 unreachable: ConnectException";
        final var silent = "Inference server on worker board-1 sent nothing for 300 s";
        handler.handle(new UpstreamRefusedException(
                RATE_LIMITED,
                "Provider nebius error 429",
                "{\"echo\": \"a prompt\"}",
                "7"
        ));
        handler.handle(new UpstreamUnreachableException(unreachable, false));
        handler.handle(new UpstreamStreamFailedException(silent));

        assertThat(output)
                .contains("Chat refused (RATE_LIMITED): Provider nebius error 429")
                .contains("Chat failed: " + unreachable)
                .contains("Chat failed: " + silent)
                .doesNotContain("a prompt");
    }

    @Test
    void aServerBehindDeckThatsConfiguredWronglyIsABadGateway() {
        final var response = handler.handle(
                new UpstreamConfigurationException("Inference server on worker board-1 rejected DECK's key")
        );

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(String.valueOf(response.getBody()))
                .contains("upstream_error")
                .contains("Inference server on worker board-1 rejected DECK's key");
    }

    @Test
    void aBrokenStreamKeepsItsCause() {
        final var cause = new IOException("connection reset");
        final var exception = new UpstreamStreamFailedException(
                "Provider nebius's stream broke off",
                cause
        );
        assertThat(exception.getMessage()).isEqualTo("Provider nebius's stream broke off");
        assertThat(exception.getCause()).isSameAs(cause);
    }
}
