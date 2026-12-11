package com.strgmai.worker.controller;

import static java.util.Comparator.comparing;
import static java.util.stream.Collectors.joining;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import com.strgmai.worker.exception.InstanceConflictException;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import com.strgmai.worker.exception.UnknownInstanceException;
import com.strgmai.worker.mapper.WorkerApiMapper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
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
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.exc.StreamReadException;

/**
 * Every error the worker returns has the documented body, including the ones Spring MVC raises (an unreadable body,
 * an id that isn't a UUID, an unknown path, a wrong method) and unexpected failures, which become a 500.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final String INVALID_REQUEST = "invalid_request_error";

    private static ResponseEntity<Object> errorResponse(
            final HttpStatusCode status,
            final String type,
            final String message,
            final @Nullable String param
    ) {
        return ResponseEntity.status(status).contentType(APPLICATION_JSON).body(WorkerApiMapper.errorResponse(message, type, param));
    }

    @ExceptionHandler(InvalidInstanceStartException.class)
    public ResponseEntity<Object> handle(final InvalidInstanceStartException exception) {
        return errorResponse(BAD_REQUEST, INVALID_REQUEST, String.valueOf(exception.getMessage()), exception.param());
    }

    @ExceptionHandler(UnknownInstanceException.class)
    public ResponseEntity<Object> handle(final UnknownInstanceException exception) {
        return errorResponse(NOT_FOUND, "not_found", String.valueOf(exception.getMessage()), null);
    }

    @ExceptionHandler(InstanceConflictException.class)
    public ResponseEntity<Object> handle(final InstanceConflictException exception) {
        return errorResponse(CONFLICT, "instance_conflict", String.valueOf(exception.getMessage()), null);
    }

    /** Anything else: a 500, without the exception's details, which are logged. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handle(final Exception exception) {
        log.error("Unhandled error", exception);
        return errorResponse(INTERNAL_SERVER_ERROR, "server_error", "Internal server error", null);
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            final HttpMessageNotReadableException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var message = exception.getMostSpecificCause() instanceof StreamReadException ? "The request body isn't valid JSON"
                : "The request body is missing, or doesn't match the expected schema";
        return errorResponse(status, INVALID_REQUEST, message, null);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            final MethodArgumentNotValidException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var fieldErrors = exception.getBindingResult().getFieldErrors().stream()
                .sorted(comparing(FieldError::getField))
                .toList();
        final var details = fieldErrors.stream()
                .map(fieldError -> fieldError.getField() + " " + fieldError.getDefaultMessage())
                .collect(joining("; "));
        return errorResponse(status, INVALID_REQUEST, "Invalid request body: " + details,
                fieldErrors.isEmpty() ? null : fieldErrors.getFirst().getField());
    }

    /** A path variable that isn't what the document says, such as an instance id that isn't a UUID. */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(
            final TypeMismatchException exception,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var parameterName = exception instanceof MethodArgumentTypeMismatchException mismatch ? mismatch.getName()
                : String.valueOf(exception.getPropertyName());
        return errorResponse(status, INVALID_REQUEST, parameterName + " must be a UUID", parameterName);
    }

    /** Every other exception Spring MVC raises, e.g. an unknown path (404) or a wrong method (405). */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            final Exception exception,
            final @Nullable Object body,
            final HttpHeaders headers,
            final HttpStatusCode status,
            final WebRequest request
    ) {
        final var type = status.isSameCodeAs(NOT_FOUND) ? "not_found" : status.is4xxClientError() ? INVALID_REQUEST : "server_error";
        final var detail = exception instanceof NoResourceFoundException noResource ? "Unknown path: /" + noResource.getResourcePath()
                : exception instanceof ErrorResponse errorResponse ? errorResponse.getBody().getDetail() : null;
        final var message = detail != null ? detail : HttpStatus.valueOf(status.value()).getReasonPhrase();
        return ResponseEntity.status(status).headers(headers).contentType(APPLICATION_JSON)
                .body(WorkerApiMapper.errorResponse(message, type, null));
    }
}
