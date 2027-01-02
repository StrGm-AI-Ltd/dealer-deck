package com.strgmai.dealer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.TEXT_PLAIN;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.strgmai.types.SessionId;
import com.strgmai.dealer.api.model.ErrorResponse;
import com.strgmai.dealer.exception.DeckContractBrokenException;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.exception.ModelNotFoundException;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Path;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.net.ConnectException;
import java.util.List;
import java.util.Set;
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
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every error that DEALER returns has the documented body. DEALER's own failures and Spring MVC's failures both have
 * this body, including the failures that DEALER's current API can't raise over HTTP. A chat stream that failed before
 * it sent anything loses its headers (#116).
 */
class ApiExceptionHandlerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ApiExceptionHandler handler = new ApiExceptionHandler();
    private final ServletWebRequest webRequest = new ServletWebRequest(
            new MockHttpServletRequest()
    );

    private record Bounded(@Min(1) int leases) {}

    private record Items(List<Integer> values) {}

    @SuppressWarnings("unused")
    private void handlerMethod(final String sessionId) {
    }

    private static MethodParameter sessionIdParameter() throws NoSuchMethodException {
        return new MethodParameter(
                ApiExceptionHandlerTest.class.getDeclaredMethod("handlerMethod", String.class),
                0
        );
    }

    private static ErrorResponse errorBody(final ResponseEntity<Object> response) {
        assertThat(response.getBody()).isInstanceOf(ErrorResponse.class);
        return (ErrorResponse) response.getBody();
    }

    /** A response as a chat stream leaves it before the stream fails: its headers are set, and nothing is sent. */
    /** A request whose session DEALER hasn't opened: it has no session id. */
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    private static MockHttpServletResponse unsentStream() {
        final var response = new MockHttpServletResponse();
        response.setHeader("X-Dealer-Server", "stub");
        response.setHeader("X-Dealer-Profile", "small-a");
        return response;
    }

    @Test
    void dealersOwnRejectionsKeepTheirStatusTypeAndParam() {
        final var rejected = handler.handle(
                new ApiException(
                        BAD_REQUEST,
                        "invalid_request_error",
                        "X-Request-Priority must be between 1 and 100",
                        "X-Request-Priority"
                )
        );
        assertThat(rejected.getStatusCode()).isEqualTo(BAD_REQUEST);
        assertThat(errorBody(rejected).getError().getParam()).isEqualTo("X-Request-Priority");
        final var notFound = handler.handle(
                new ModelNotFoundException("No model profile serves \"x\" for client agent-a")
        );
        assertThat(notFound.getStatusCode()).isEqualTo(NOT_FOUND);
        assertThat(errorBody(notFound).getError().getType()).isEqualTo("model_not_found");
    }

    @Test
    void aStreamThatFailedBeforeSendingAnythingLosesItsHeaders() {
        final var response = unsentStream();
        final var unavailable = handler.handleUnavailable(
                new LeaseUnavailableException("Lease lease-1 never became ready"),
                request,
                response
        );
        assertThat(unavailable.getStatusCode()).isEqualTo(SERVICE_UNAVAILABLE);
        assertThat(response.getHeader("X-Dealer-Server")).isNull();
        assertThat(response.getHeader("X-Dealer-Profile")).isNull();
        assertThat(
                handler.handleUnavailable(
                        new DeckUnreachableException(
                                "DECK server stub unreachable",
                                new ConnectException("Connection refused")
                        ),
                        request,
                        unsentStream()
                )
                        .getStatusCode()
        )
                .isEqualTo(SERVICE_UNAVAILABLE);
        final var broken = handler.handle(
                new DeckStreamFailedException("DECK server stub's stream broke off"),
                request,
                unsentStream()
        );
        assertThat(broken.getStatusCode()).isEqualTo(BAD_GATEWAY);
        assertThat(errorBody(broken).getError().getType()).isEqualTo("server_error");
    }

    /** The handler clears the stream's headers, but keeps the session's id, which every answer carries (#606). */
    @Test
    void aStreamThatFailedBeforeSendingAnythingKeepsItsSessionId() {
        final var requestWithSession = new MockHttpServletRequest();
        requestWithSession.setAttribute(ChatController.SESSION_ID_ATTRIBUTE, new SessionId("s-1"));
        final var response = unsentStream();
        handler.handleUnavailable(
                new LeaseUnavailableException("Lease lease-1 never became ready"),
                requestWithSession,
                response
        );
        assertThat(response.getHeader("X-Session-Id")).isEqualTo("s-1");
        assertThat(response.getHeader("X-Dealer-Server")).isNull();
        final var responseWithoutSession = unsentStream();
        handler.handle(
                new DeckStreamFailedException("DECK server stub's stream broke off"),
                request,
                responseWithoutSession
        );
        assertThat(responseWithoutSession.getHeader("X-Session-Id")).isNull();
    }

    /** DECK answered outside deck.yaml: a 502 that names the server, and a warning for the operator (#211). */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anAnswerOutsideDeckYamlIsA502AndAWarning(final CapturedOutput output) {
        final var response = unsentStream();
        final var message = "DECK server stub answered outside deck.yaml";
        final var springsRefusal = new IllegalArgumentException(
                "Status code '-1' should be a three-digit positive integer"
        );
        final var broken = handler.handle(
                new DeckContractBrokenException(message, springsRefusal),
                request,
                response
        );
        assertThat(broken.getStatusCode()).isEqualTo(BAD_GATEWAY);
        assertThat(errorBody(broken).getError().getType()).isEqualTo("server_error");
        assertThat(errorBody(broken).getError().getMessage()).isEqualTo(message);
        assertThat(response.getHeader("X-Dealer-Server")).isNull();
        assertThat(output.getOut()).contains("Answering 502: " + message);
    }

    /** A response already committed keeps its headers: they're sent, and resetting it would fail. */
    @Test
    void aCommittedResponseKeepsItsHeaders() throws IOException {
        final var response = unsentStream();
        response.flushBuffer();
        handler.handle(
                new DeckStreamFailedException("DECK server stub's stream broke off"),
                request,
                response
        );
        assertThat(response.getHeader("X-Dealer-Server")).isEqualTo("stub");
        assertThat(handler.handle(new IllegalStateException("broken"), request, response)).isNull();
    }

    @Test
    void decksRefusalKeepsItsStatusAndBodyOrNamesItsStatus() {
        final var deckErrorBody = "{\"error\":{\"message\":\"Rate limit reached\",\"type\":\"rate_limit\"}}";
        final var withBody = handler.handle(
                new DeckErrorException(429, deckErrorBody),
                request,
                unsentStream()
        );
        assertThat(withBody.getStatusCode().value()).isEqualTo(429);
        assertThat(withBody.getHeaders().getContentType()).isEqualTo(APPLICATION_JSON);
        assertThat(withBody.getBody()).isEqualTo(deckErrorBody);
        final var withoutBody = handler.handle(
                new DeckErrorException(503, ""),
                request,
                unsentStream()
        );
        assertThat(withoutBody.getBody())
                .isEqualTo(
                        "{\"error\":{\"message\":\"DECK error 503\",\"type\":\"server_error\"}}"
                );
    }

    @Test
    void anUnexpectedFailureIsA500WithoutItsDetails() {
        final var response = unsentStream();
        final var failure = handler.handle(
                new IllegalStateException("secret details"),
                request,
                response
        );
        assertThat(failure).isNotNull();
        assertThat(failure.getStatusCode()).isEqualTo(INTERNAL_SERVER_ERROR);
        assertThat(errorBody(failure).getError().getMessage()).isEqualTo("Internal server error");
        assertThat(response.getHeader("X-Dealer-Server")).isNull();
    }

    @Test
    void anExceptionWithoutAMessageIsNamedByItsClass() {
        assertThat(ApiExceptionHandler.message(new IllegalStateException()))
                .isEqualTo("IllegalStateException");
    }

    /** DEALER has no Bean Validation provider, so the violation is made by hand, as a validator would report it. */
    @Test
    void aConstraintViolationNamesTheParameter() {
        final ConstraintViolation<?> violation = mock(ConstraintViolation.class);
        final var propertyPath = mock(Path.class);
        when(propertyPath.toString()).thenReturn("listModels.limit");
        when(violation.getPropertyPath()).thenReturn(propertyPath);
        final var response = handler.handle(
                new ConstraintViolationException("limit: must be at least 1", Set.of(violation))
        );
        assertThat(errorBody(response).getError().getParam()).isEqualTo("limit");
        assertThat(
                errorBody(handler.handle(new ConstraintViolationException("invalid", Set.of())))
                        .getError()
                        .getParam()
        )
                .isNull();
    }

    @Test
    void anInvalidBodyNamesItsFirstField() throws Exception {
        final var bindingResult = new BeanPropertyBindingResult(new Bounded(0), "bounded");
        bindingResult.rejectValue("leases", "Min", "must be at least 1");
        final var invalid = handler.handleMethodArgumentNotValid(
                new MethodArgumentNotValidException(sessionIdParameter(), bindingResult),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(invalid).getError().getMessage())
                .isEqualTo("Invalid request body: leases must be at least 1");
        assertThat(errorBody(invalid).getError().getParam()).isEqualTo("leases");
        final var noFieldErrors = handler.handleMethodArgumentNotValid(
                new MethodArgumentNotValidException(
                        sessionIdParameter(),
                        new BeanPropertyBindingResult(new Bounded(0), "bounded")
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(noFieldErrors).getError().getParam()).isNull();
    }

    @Test
    void aTypeMismatchAMissingParameterOrAMissingHeaderIsNamed() throws Exception {
        final var mismatch = handler.handleTypeMismatch(
                new MethodArgumentTypeMismatchException(
                        "high",
                        Integer.class,
                        "X-Request-Priority",
                        sessionIdParameter(),
                        null
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(mismatch).getError().getParam()).isEqualTo("X-Request-Priority");
        assertThat(
                errorBody(
                        handler.handleTypeMismatch(
                                new TypeMismatchException("x", Integer.class),
                                new HttpHeaders(),
                                BAD_REQUEST,
                                webRequest
                        )
                )
                        .getError()
                        .getType()
        )
                .isEqualTo("invalid_request_error");
        assertThat(
                errorBody(
                        handler.handleMissingServletRequestParameter(
                                new MissingServletRequestParameterException("limit", "int"),
                                new HttpHeaders(),
                                BAD_REQUEST,
                                webRequest
                        )
                )
                        .getError()
                        .getParam()
        )
                .isEqualTo("limit");
        assertThat(
                errorBody(
                        handler.handleServletRequestBindingException(
                                new MissingRequestHeaderException(
                                        "X-Session-Id",
                                        sessionIdParameter()
                                ),
                                new HttpHeaders(),
                                BAD_REQUEST,
                                webRequest
                        )
                )
                        .getError()
                        .getMessage()
        )
                .isEqualTo("Missing required header X-Session-Id");
        assertThat(
                errorBody(
                        handler.handleServletRequestBindingException(
                                new ServletRequestBindingException("Bad binding"),
                                new HttpHeaders(),
                                BAD_REQUEST,
                                webRequest
                        )
                )
                        .getError()
                        .getMessage()
        )
                .isEqualTo("Bad binding");
    }

    @Test
    void anUnreadableBodyIsNamedByWhatWentWrong() {
        final var notJson = notReadable(readFailure("{"));
        assertThat(errorBody(notJson).getError().getMessage())
                .isEqualTo("The request body isn't valid JSON");
        final var wrongItem = notReadable(readFailure("{\"values\": [\"one\", 2]}"));
        assertThat(errorBody(wrongItem).getError().getParam()).isEqualTo("values[0]");
        assertThat(errorBody(wrongItem).getError().getMessage())
                .isEqualTo("The request body doesn't match the expected schema at values[0]");
        final var withoutPath = notReadable(readFailure("\"not an object\""));
        assertThat(errorBody(withoutPath).getError().getMessage())
                .isEqualTo("The request body doesn't match the expected schema");
        final var missing = handler.handleHttpMessageNotReadable(
                new HttpMessageNotReadableException(
                        "Required request body is missing",
                        new MockHttpInputMessage(new byte[0])
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
        assertThat(errorBody(missing).getError().getMessage())
                .isEqualTo("The request body is missing or unreadable");
    }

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

    private ResponseEntity<Object> notReadable(final JacksonException cause) {
        return handler.handleHttpMessageNotReadable(
                new HttpMessageNotReadableException(
                        "unreadable",
                        cause,
                        new MockHttpInputMessage(new byte[0])
                ),
                new HttpHeaders(),
                BAD_REQUEST,
                webRequest
        );
    }

    private static JacksonException readFailure(final String json) {
        try {
            JSON.readValue(json, Items.class);
        } catch (JacksonException exception) {
            return exception;
        }
        throw new AssertionError(json + " was read without failing");
    }
}
