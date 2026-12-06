package com.cebp.location.common;

import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Turns every failure into the shared ApiError body. Temporary database trouble is 503, not 500. */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Object> handleApiException(ApiException ex) {
        return build(ex.getStatus(), ex.getCode(), ex.getMessage(), ex.getDetails(), HttpHeaders.EMPTY);
    }

    @ExceptionHandler({PessimisticLockingFailureException.class, QueryTimeoutException.class,
            DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<Object> handleTemporaryFailure(Exception ex) {
        log.warn("Temporary failure, asking the client to retry: {}", ex.toString());
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "1");
        return build(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.SERVICE_BUSY,
                "The service is temporarily busy. Retry shortly.", null, headers);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred.", null, HttpHeaders.EMPTY);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.valueOf(statusCode.value());
        ErrorCode code = status == HttpStatus.NOT_FOUND ? ErrorCode.NOT_FOUND
                : status.is4xxClientError() ? ErrorCode.VALIDATION_ERROR : ErrorCode.INTERNAL_ERROR;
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

    private ResponseEntity<Object> build(HttpStatus status, ErrorCode code, String message,
                                         List<ApiError.Detail> details, HttpHeaders headers) {
        ApiError error = new ApiError(code.name(), message, clock.instant(),
                MDC.get(CorrelationIdFilter.MDC_KEY), details);
        return new ResponseEntity<>(error, headers, status);
    }
}
