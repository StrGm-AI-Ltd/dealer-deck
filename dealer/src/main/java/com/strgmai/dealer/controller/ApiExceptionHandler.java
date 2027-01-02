package com.strgmai.dealer.controller;

import static com.strgmai.dealer.controller.ChatController.SESSION_ID_ATTRIBUTE;
import static com.strgmai.dealer.controller.ChatController.SESSION_ID_HEADER;
import static com.strgmai.util.Nulls.mapNullable;
import static java.util.Comparator.comparing;
import static java.util.stream.Collectors.joining;
import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import com.strgmai.dealer.exception.DeckContractBrokenException;
import com.strgmai.dealer.exception.DeckErrorException;
import com.strgmai.dealer.exception.DeckStreamFailedException;
import com.strgmai.dealer.exception.DeckUnreachableException;
import com.strgmai.dealer.exception.LeaseUnavailableException;
import com.strgmai.dealer.exception.ModelNotFoundException;
import com.strgmai.dealer.mapper.DealerApiMapper;
import com.strgmai.types.SessionId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;

/**
 * Every error that DEALER returns has the documented OpenAI-style body. The errors that Spring MVC raises have this
 * body too: an unreadable body, a bad header, an unknown path or a wrong method. Unexpected failures become a 500, with
 * this body too.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    private static ResponseEntity<Object> errorResponse(
            final HttpStatusCode status,
            final String type,
            final String message,
            final @Nullable String param
    ) {
        return ResponseEntity.status(status).contentType(APPLICATION_JSON)
                .body(DealerApiMapper.errorResponse(message, type, param));
    }

    private static ResponseEntity<Object> invalidRequest(
            final HttpStatusCode status,
            final String message,
            final @Nullable String param
    ) {
        return errorResponse(status, "invalid_request_error", message, param);
    }

    /** An exception's message, or its class name when it has none. */
    static String message(final Throwable exception) {
        return exception.getMessage() != null ? exception.getMessage() : exception.getClass().getSimpleName();
    }

    /**
     * A chat stream that failed before it sent anything has its headers set but not sent (#116). Before an exception
     * handler runs, Spring clears the content type and the buffer, but leaves the other headers in place. The stream's
     * placement headers ({@code X-Dealer-Server}, {@code X-Dealer-Profile} and {@code X-Dealer-Egress}) would then
     * name a server for a request that failed. So this method resets all the headers, and the error response carries
     * only its own headers. The one it keeps is the session's id, which every answer carries (D435, #606).
     */
    private static void resetUnsentStream(
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        if (!response.isCommitted()) {
            response.reset();
            if (request.getAttribute(SESSION_ID_ATTRIBUTE) instanceof SessionId sessionId) {
                response.setHeader(SESSION_ID_HEADER, sessionId.value());
            }
        }
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Object> handle(final ApiException exception) {
        return errorResponse(exception.status, exception.type, message(exception), exception.param);
    }

    @ExceptionHandler(ModelNotFoundException.class)
    public ResponseEntity<Object> handle(final ModelNotFoundException exception) {
        return errorResponse(NOT_FOUND, "model_not_found", message(exception), null);
    }

    /** A request that couldn't get a ready lease, or whose DECK server couldn't be reached. */
    @ExceptionHandler({LeaseUnavailableException.class, DeckUnreachableException.class})
    public ResponseEntity<Object> handleUnavailable(
            final RuntimeException exception,
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        resetUnsentStream(request, response);
        return errorResponse(SERVICE_UNAVAILABLE, "server_error", message(exception), null);
    }

    /** Before anything was sent, DECK's stream failed, or ended before the completion did (#116). */
    @ExceptionHandler(DeckStreamFailedException.class)
    public ResponseEntity<Object> handle(
            final DeckStreamFailedException exception,
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        resetUnsentStream(request, response);
        return errorResponse(BAD_GATEWAY, "server_error", message(exception), null);
    }

    /** DECK answered outside deck.yaml (#211): a failure upstream, which an operator should know about. */
    @ExceptionHandler(DeckContractBrokenException.class)
    public ResponseEntity<Object> handle(
            final DeckContractBrokenException exception,
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        log.warn("Answering 502: {}", message(exception), exception);
        resetUnsentStream(request, response);
        return errorResponse(BAD_GATEWAY, "server_error", message(exception), null);
    }

    /** DECK's own error, passed on with its status and body. */
    @ExceptionHandler(DeckErrorException.class)
    public ResponseEntity<Object> handle(
            final DeckErrorException exception,
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        resetUnsentStream(request, response);
        final var responseBody = exception.deckErrorBody().isBlank()
                ? "{\"error\":{\"message\":\"DECK error " + exception.deckErrorStatus() + "\",\"type\":\"server_error\"}}" : exception.deckErrorBody();
        return ResponseEntity.status(exception.deckErrorStatus())
                .contentType(APPLICATION_JSON)
                .body(responseBody);
    }

    /** A parameter outside its documented constraints, from method validation. */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> handle(final ConstraintViolationException exception) {
        final var firstPropertyPath = exception.getConstraintViolations().stream()
                .map(violation -> violation.getPropertyPath().toString())
                .sorted()
                .findFirst()
                .orElse(null);
        return invalidRequest(BAD_REQUEST, "Invalid request: " + exception.getMessage(),
                mapNullable(firstPropertyPath, propertyPath -> propertyPath.substring(propertyPath.lastIndexOf('.') + 1)));
    }

    /**
     * Anything else: a 500, without the exception's details, which are logged. A stream under way is an example of a
     * response that is already committed. Such a response has sent its status and part of its body, so no error body
     * can follow it (#116).
     */
    @ExceptionHandler(Exception.class)
    public @Nullable ResponseEntity<Object> handle(
            final Exception exception,
            final HttpServletRequest request,
            final HttpServletResponse response
    ) {
        if (response.isCommitted()) {
            log.warn("Error after the response was committed", exception);
            return null;
        }
        log.error("Unhandled error", exception);
        resetUnsentStream(request, response);
        return errorResponse(INTERNAL_SERVER_ERROR, "server_error", "Internal server error", null);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            final HttpMessageNotReadableException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var cause = exception.getMostSpecificCause();
        if (cause instanceof StreamReadException) {
            return invalidRequest(status, "The request body isn't valid JSON", null);
        }
        if (cause instanceof JacksonException mismatch) {
            final var fieldPath = fieldPathOf(mismatch);
            return invalidRequest(
                    status,
                    fieldPath == null ? "The request body doesn't match the expected schema" : "The request body doesn't match the expected schema at " + fieldPath,
                    fieldPath
            );
        }
        return invalidRequest(status, "The request body is missing or unreadable", null);
    }

    /**
     * Where the value that Jackson couldn't read is in the body, for example {@code messages[0].role}. Null if Jackson
     * didn't say.
     */
    private static @Nullable String fieldPathOf(final JacksonException exception) {
        final var fieldPath = new StringBuilder();
        exception.getPath().forEach(reference -> {
            if (reference.getPropertyName() != null) {
                fieldPath.append(fieldPath.isEmpty() ? "" : ".")
                        .append(reference.getPropertyName());
            } else if (reference.getIndex() >= 0) {
                fieldPath.append('[').append(reference.getIndex()).append(']');
            }
        });
        return fieldPath.isEmpty() ? null : fieldPath.toString();
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            final MethodArgumentNotValidException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var errors = exception.getBindingResult().getFieldErrors().stream()
                .sorted(comparing(FieldError::getField))
                .toList();
        final var details = errors.stream()
                .map(fieldError -> fieldError.getField() + " " + fieldError.getDefaultMessage())
                .collect(joining("; "));
        return invalidRequest(
                status,
                "Invalid request body: " + details,
                errors.isEmpty() ? null : errors.getFirst().getField()
        );
    }

    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            final TypeMismatchException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var parameterName = exception instanceof MethodArgumentTypeMismatchException mismatch ? mismatch.getName()
                : exception.getPropertyName();
        return invalidRequest(
                status,
                "Invalid value for %s: %s".formatted(parameterName, exception.getValue()),
                parameterName
        );
    }

    @Override
    protected ResponseEntity<Object> handleMissingServletRequestParameter(
            final MissingServletRequestParameterException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        return invalidRequest(
                status,
                "Missing required parameter " + exception.getParameterName(),
                exception.getParameterName()
        );
    }

    @Override
    protected ResponseEntity<Object> handleServletRequestBindingException(
            final ServletRequestBindingException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        if (exception instanceof MissingRequestHeaderException missingHeader) {
            return invalidRequest(
                    status,
                    "Missing required header " + missingHeader.getHeaderName(),
                    missingHeader.getHeaderName()
            );
        }
        return invalidRequest(status, message(exception), null);
    }

    /** Every other exception that Spring MVC raises, for example an unknown path (404) or a wrong method (405). */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            final Exception exception,
            final @Nullable Object body,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var type = status.isSameCodeAs(NOT_FOUND) ? "not_found" : status.is4xxClientError() ? "invalid_request_error" : "server_error";
        final var detail = exception instanceof NoResourceFoundException noResource ? "Unknown path: /" + noResource.getResourcePath()
                : exception instanceof ErrorResponse errorResponse ? errorResponse.getBody().getDetail() : null;
        final var message = detail != null ? detail : HttpStatus.valueOf(status.value()).getReasonPhrase();
        return ResponseEntity.status(status).headers(headers).contentType(APPLICATION_JSON)
                .body(DealerApiMapper.errorResponse(message, type, null));
    }
}
