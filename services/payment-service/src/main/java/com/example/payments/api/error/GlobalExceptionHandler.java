package com.example.payments.api.error;

import com.example.payments.service.exception.IdempotencyConflictException;
import com.example.payments.service.exception.IdempotencyKeyReusedException;
import com.example.payments.service.exception.IdempotencyRequestInProgressException;
import com.example.payments.service.exception.InvalidIdempotencyKeyException;
import com.example.payments.service.exception.InvalidPaymentStateException;
import com.example.payments.service.exception.MissingIdempotencyKeyException;
import com.example.payments.service.exception.PaymentBelongsToOrderException;
import com.example.payments.service.exception.PaymentNotFoundException;
import com.example.payments.service.exception.PaymentNotRefundableException;
import com.example.payments.service.exception.PaymentRefusedException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Maps failures to {@link ApiError}s. The exceptions of this service carry messages written for the caller and
 * are passed on; what comes from the framework or the database is never echoed, because it names classes,
 * tables and statements.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidationException(MethodArgumentNotValidException ex,
                                                              HttpServletRequest request) {
        List<String> details = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .toList();

        return build(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Request validation failed", request, details);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadableBody(HttpMessageNotReadableException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "The request body is missing or is not valid JSON", request, List.of());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleParameterType(MethodArgumentTypeMismatchException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER", "A request parameter has the wrong format", request,
                List.of(ex.getName() + ": the value is not valid"));
    }

    @ExceptionHandler({MissingRequestHeaderException.class, MissingIdempotencyKeyException.class})
    public ResponseEntity<ApiError> handleMissingIdempotency(Exception ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST,
                "MISSING_IDEMPOTENCY_KEY",
                "Idempotency-Key header is required",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    public ResponseEntity<ApiError> handleInvalidIdempotencyKey(InvalidIdempotencyKeyException ex, HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST,
                "INVALID_IDEMPOTENCY_KEY",
                "The Idempotency-Key cannot be used",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ApiError> handleIdempotencyConflict(IdempotencyConflictException ex,
                                                               HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "IDEMPOTENCY_KEY_CONFLICT",
                "Idempotency key conflict",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    public ResponseEntity<ApiError> handleIdempotencyKeyReused(IdempotencyKeyReusedException ex,
                                                                HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "IDEMPOTENCY_KEY_REUSED",
                "The Idempotency-Key was already used for a different request",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(IdempotencyRequestInProgressException.class)
    public ResponseEntity<ApiError> handleIdempotencyInProgress(IdempotencyRequestInProgressException ex,
                                                                 HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "IDEMPOTENCY_REQUEST_IN_PROGRESS",
                "An idempotent request with this key is currently being processed",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(PaymentNotFoundException.class)
    public ResponseEntity<ApiError> handleNotFound(PaymentNotFoundException ex, HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND,
                "PAYMENT_NOT_FOUND",
                "Payment was not found",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(PaymentBelongsToOrderException.class)
    public ResponseEntity<ApiError> handleBelongsToOrder(PaymentBelongsToOrderException ex, HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "PAYMENT_BELONGS_TO_ORDER",
                "The payment is managed by its order",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(InvalidPaymentStateException.class)
    public ResponseEntity<ApiError> handleInvalidState(InvalidPaymentStateException ex, HttpServletRequest request) {
        return build(HttpStatus.UNPROCESSABLE_ENTITY,
                "INVALID_PAYMENT_STATE",
                "Payment transition is not allowed",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(PaymentNotRefundableException.class)
    public ResponseEntity<ApiError> handleNotRefundable(PaymentNotRefundableException ex, HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "PAYMENT_NOT_REFUNDABLE",
                "The payment cannot be refunded",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(PaymentRefusedException.class)
    public ResponseEntity<ApiError> handleRefused(PaymentRefusedException ex, HttpServletRequest request) {
        return build(HttpStatus.UNPROCESSABLE_ENTITY,
                "PAYMENT_REFUSED",
                "The payment provider refused the operation",
                request,
                List.of(ex.getMessage()));
    }

    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> handleConcurrentModification(ObjectOptimisticLockingFailureException ex,
                                                                  HttpServletRequest request) {
        return build(HttpStatus.CONFLICT,
                "CONCURRENT_MODIFICATION",
                "Payment was modified concurrently, please retry",
                request,
                List.of());
    }

    /**
     * Everything else. The framework reports a request it refuses (wrong HTTP method, wrong media type, unknown
     * path) as an {@link ErrorResponse} that already carries the right status; that status is kept. Anything
     * other than that is a failure of this service: it is logged with its cause and answered with a 500 that
     * says nothing about it.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleGeneric(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse refused && refused.getStatusCode().is4xxClientError()) {
            HttpStatusCode status = refused.getStatusCode();
            HttpStatus known = HttpStatus.resolve(status.value());
            return build(status, "REQUEST_REJECTED", known == null ? "The request was rejected" : known.getReasonPhrase(),
                    request, List.of());
        }
        log.error("Unhandled exception for {} {}", request.getMethod(), request.getRequestURI(), ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_SERVER_ERROR",
                "An unexpected error occurred",
                request,
                List.of());
    }

    private ResponseEntity<ApiError> build(HttpStatusCode status,
                                           String code,
                                           String message,
                                           HttpServletRequest request,
                                           List<String> details) {
        ApiError error = new ApiError();
        error.setTimestamp(OffsetDateTime.now());
        error.setStatus(status.value());
        error.setErrorCode(code);
        error.setMessage(message);
        error.setPath(request.getRequestURI());
        error.setDetails(details);

        return ResponseEntity.status(status).body(error);
    }

    private String formatFieldError(FieldError fieldError) {
        return fieldError.getField() + ": " + fieldError.getDefaultMessage();
    }
}
