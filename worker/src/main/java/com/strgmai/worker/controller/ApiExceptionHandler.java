package com.strgmai.worker.controller;

import static com.strgmai.worker.api.model.WorkerErrorCode.LINK_DOWN;
import static com.strgmai.worker.api.model.WorkerErrorCode.MODEL_FILES_MISSING;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import com.strgmai.worker.exception.InstanceConflictException;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import com.strgmai.worker.exception.LinkDownException;
import com.strgmai.worker.exception.ModelFilesMissingException;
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
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;

/**
 * Every error that the worker returns has the documented body, including unexpected failures, which become a 500. The
 * errors that Spring MVC raises have the same body. They include an unreadable body, an id that isn't a UUID, an
 * unknown path and a wrong method.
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
        return errorResponse(status, type, message, param, null);
    }

    private static ResponseEntity<Object> errorResponse(
            final HttpStatusCode status,
            final String type,
            final String message,
            final @Nullable String param,
            final @Nullable String code
    ) {
        return ResponseEntity.status(status)
                .contentType(APPLICATION_JSON)
                .body(WorkerApiMapper.errorResponse(message, type, param, code));
    }

    /**
     * A main instance whose model files aren't on the disk: a 409 with a code of its own. It's a 409 because the
     * worker's state conflicts, not the request. It has a code of its own because a copy of the files ends the
     * conflict, unlike the other refused starts. A DECK that doesn't know the code fails the start without refusing the
     * worker, as it does for any 409.
     */
    @ExceptionHandler(ModelFilesMissingException.class)
    public ResponseEntity<Object> handle(final ModelFilesMissingException exception) {
        log.warn("Refused a start request: {}", exception.getMessage());
        return errorResponse(
                CONFLICT,
                INVALID_REQUEST,
                String.valueOf(exception.getMessage()),
                "model",
                MODEL_FILES_MISSING.getValue()
        );
    }

    /**
     * A part of a split while the worker's link is down: a 409 with a code of its own (D429). The link coming up ends
     * the conflict, so DECK doesn't keep the worker out of the profile. A DECK that doesn't know the code fails the
     * start without refusing the worker, as it does for any 409.
     */
    @ExceptionHandler(LinkDownException.class)
    public ResponseEntity<Object> handle(final LinkDownException exception) {
        log.warn("Refused a start request: {}", exception.getMessage());
        return errorResponse(
                CONFLICT,
                INVALID_REQUEST,
                String.valueOf(exception.getMessage()),
                null,
                LINK_DOWN.getValue()
        );
    }

    @ExceptionHandler(InvalidInstanceStartException.class)
    public ResponseEntity<Object> handle(final InvalidInstanceStartException exception) {
        log.warn("Refused a start request: {}", exception.getMessage());
        return errorResponse(
                BAD_REQUEST,
                INVALID_REQUEST,
                String.valueOf(exception.getMessage()),
                exception.param()
        );
    }

    @ExceptionHandler(UnknownInstanceException.class)
    public ResponseEntity<Object> handle(final UnknownInstanceException exception) {
        // routine: DECK reads a stopped instance until it's gone
        log.debug("{}", exception.getMessage());
        return errorResponse(NOT_FOUND, "not_found", String.valueOf(exception.getMessage()), null);
    }

    @ExceptionHandler(InstanceConflictException.class)
    public ResponseEntity<Object> handle(final InstanceConflictException exception) {
        log.warn("Refused a start request: {}", exception.getMessage());
        return errorResponse(
                CONFLICT,
                "instance_conflict",
                String.valueOf(exception.getMessage()),
                null
        );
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
        if (exception.getMostSpecificCause() instanceof StreamReadException) {
            log.warn("Refused {}: the body isn't valid JSON", request.getDescription(false));
            return errorResponse(
                    status,
                    INVALID_REQUEST,
                    "The request body isn't valid JSON",
                    null
            );
        }
        final var field = fieldIn(exception);
        final var message = field == null ? "The request body is missing, or doesn't match the expected schema"
                : "The request body's " + field + " doesn't match the expected schema";
        log.warn("Refused {}: {}", request.getDescription(false), message);
        return errorResponse(status, INVALID_REQUEST, message, field);
    }

    /**
     * The top-level field where the body couldn't be read, if Jackson names the field. One example is a helper's
     * malformed address.
     */
    private static @Nullable String fieldIn(final HttpMessageNotReadableException exception) {
        return exception.getCause() instanceof JacksonException jacksonException && !jacksonException.getPath().isEmpty()
                ? jacksonException.getPath().getFirst().getPropertyName()
                : null;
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
        log.warn("Refused {}: {} isn't a UUID", request.getDescription(false), parameterName);
        return errorResponse(
                status,
                INVALID_REQUEST,
                parameterName + " must be a UUID",
                parameterName
        );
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
        final var type = status.isSameCodeAs(NOT_FOUND) ? "not_found" : status.is4xxClientError() ? INVALID_REQUEST : "server_error";
        final var detail = exception instanceof NoResourceFoundException noResource ? "Unknown path: /" + noResource.getResourcePath()
                : exception instanceof ErrorResponse errorResponse ? errorResponse.getBody().getDetail() : null;
        final var message = detail != null ? detail : HttpStatus.valueOf(status.value()).getReasonPhrase();
        if (status.is5xxServerError()) {
            log.error(
                    "Failed {} with {}: {}",
                    request.getDescription(false),
                    status.value(),
                    message,
                    exception
            );
        } else {
            log.warn(
                    "Refused {} with {}: {}",
                    request.getDescription(false),
                    status.value(),
                    message
            );
        }
        return ResponseEntity.status(status).headers(headers).contentType(APPLICATION_JSON)
                .body(WorkerApiMapper.errorResponse(message, type, null));
    }
}
