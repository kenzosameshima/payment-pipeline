package com.example.inventory.api;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns failures into problem details. What a request got wrong is said in words of this service or of the framework, which
 * do not repeat the request; what went wrong inside is said in the log only.
 */
@RestControllerAdvice
class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * What a controller refuses, a parameter that breaks its constraints, and a request refused before it reached a
     * controller: 401 and 403, which the http-security library reports this way.
     */
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail refused(ResponseStatusException ex) {
        return ex.getBody();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail unreadableBody(HttpMessageNotReadableException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The request body is missing or is not valid");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail wrongType(MethodArgumentTypeMismatchException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The parameter " + ex.getName() + " is not valid");
    }

    /**
     * Everything else. The framework reports a request it refuses (an invalid body, a missing parameter, a wrong method or
     * media type) as an {@link ErrorResponse} with the right status and headers; those are kept. Anything other than that is
     * a failure of this service.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse refused && refused.getStatusCode().is4xxClientError()) {
            return ResponseEntity.status(refused.getStatusCode()).headers(refused.getHeaders())
                    .body(ProblemDetail.forStatus(refused.getStatusCode()));
        }
        log.error("Unhandled exception for {} {}", request.getMethod(), request.getRequestURI(), ex);
        return ResponseEntity.internalServerError()
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred"));
    }
}
