package com.cebp.fleet.common;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns every failure into the single ApiError format.
 * Spring's own errors (bad JSON, wrong method, unknown URL...) are caught by extending
 * ResponseEntityExceptionHandler; anything unexpected becomes 500 INTERNAL_ERROR.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String RETRY_AFTER_SECONDS = "1";

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Object> handleApiException(ApiException ex) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage(), ex.getDetails(), HttpHeaders.EMPTY);
    }

    /**
     * Another request changed the same row first (JPA @Version check on vehicles).
     * The caller can re-read and retry, so this is 409 and not 500.
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<Object> handleOptimisticLock(OptimisticLockingFailureException ex) {
        log.warn("Optimistic lock failure: {}", ex.getMessage());
        return build(HttpStatus.CONFLICT, ErrorCode.CONCURRENT_MODIFICATION,
                "The resource was changed by another request. Re-read it and retry.", null, HttpHeaders.EMPTY);
    }

    /**
     * A unique index caught a race the application-level checks missed (two riders on one vehicle,
     * duplicate label...). Only unique violations (SQLSTATE 23505) are conflicts; any other integrity
     * error is a bug and stays 500.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Object> handleIntegrityViolation(DataIntegrityViolationException ex) {
        if (!UNIQUE_VIOLATION.equals(sqlState(ex))) {
            return handleUnexpected(ex);
        }
        String detail = String.valueOf(ex.getMostSpecificCause().getMessage());
        log.warn("Unique constraint violation: {}", detail);
        if (detail.contains("vehicles_label_key")) {
            return build(HttpStatus.CONFLICT, ErrorCode.DUPLICATE_VEHICLE_LABEL,
                    "A vehicle with this label already exists.", null, HttpHeaders.EMPTY);
        }
        if (detail.contains("uq_rentals_one_active_per_vehicle")) {
            return build(HttpStatus.CONFLICT, ErrorCode.VEHICLE_NOT_AVAILABLE,
                    "Vehicle is already rented.", null, HttpHeaders.EMPTY);
        }
        if (detail.contains("uq_rentals_one_active_per_rider")) {
            return build(HttpStatus.CONFLICT, ErrorCode.RIDER_HAS_ACTIVE_RENTAL,
                    "The rider already has an active rental.", null, HttpHeaders.EMPTY);
        }
        return build(HttpStatus.CONFLICT, ErrorCode.CONFLICT,
                "The request conflicts with the current state. Re-read and retry.", null, HttpHeaders.EMPTY);
    }

    /**
     * Lock wait timeout, deadlock, serialization failure, no free DB connection, DB unreachable,
     * statement timeout: all temporary. 503 + Retry-After tells clients it is safe to retry.
     */
    @ExceptionHandler({PessimisticLockingFailureException.class, QueryTimeoutException.class,
            DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<Object> handleTemporaryFailure(Exception ex) {
        log.warn("Temporary failure, asking the client to retry: {}", ex.toString());
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        return build(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.SERVICE_BUSY,
                "The service is temporarily busy. Retry shortly.", null, headers);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred.", null, HttpHeaders.EMPTY);
    }

    /** Bean validation failures on request bodies: list each bad field. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers,
                                                                  HttpStatusCode status,
                                                                  WebRequest request) {
        List<ApiError.Detail> details = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> new ApiError.Detail(fe.getField(), fe.getDefaultMessage()))
                .toList();
        return build(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR,
                "Request validation failed.", details, headers);
    }

    /** All other Spring MVC errors (malformed JSON, bad query value, unknown URL, wrong method...). */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.valueOf(statusCode.value());
        ErrorCode code;
        if (status == HttpStatus.NOT_FOUND) {
            code = ErrorCode.NOT_FOUND;
        } else if (status.is4xxClientError()) {
            code = ErrorCode.VALIDATION_ERROR;
        } else {
            code = ErrorCode.INTERNAL_ERROR;
        }

        String message;
        List<ApiError.Detail> details = null;
        if (ex instanceof HttpMessageNotReadableException) {
            message = "Request body is missing or malformed.";
        } else if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            message = "Request validation failed.";
            details = List.of(new ApiError.Detail(mismatch.getName(), "invalid value"));
        } else if (ex instanceof TypeMismatchException) {
            message = "Request validation failed.";
        } else if (status == HttpStatus.NOT_FOUND) {
            message = "Resource not found.";
        } else {
            message = status.getReasonPhrase() + ".";
        }
        return build(status, code, message, details, headers);
    }

    /** SQLSTATE of the first SQLException in the cause chain, or null. */
    private static String sqlState(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    private ResponseEntity<Object> build(HttpStatus status, ErrorCode code, String message,
                                         List<ApiError.Detail> details, HttpHeaders headers) {
        ApiError error = new ApiError(code.name(), message, clock.instant(),
                MDC.get(CorrelationIdFilter.MDC_KEY), details);
        return new ResponseEntity<>(error, headers, status);
    }
}
