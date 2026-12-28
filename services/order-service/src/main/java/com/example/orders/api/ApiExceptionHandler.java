package com.example.orders.api;

import com.example.orders.order.IdempotencyKeyReusedException;
import com.example.orders.order.InterventionRefusedException;
import com.example.orders.order.InvalidOrderException;
import com.example.orders.order.OrderNotFoundException;
import com.example.orders.order.PriceChangedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns the service's own exceptions into problem details that say what is wrong. Only these exceptions' messages
 * are exposed, because they are written for the caller; the messages of unexpected exceptions stay out of
 * responses.
 */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(InvalidOrderException.class)
    ProblemDetail invalidOrder(InvalidOrderException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail keyReused(IdempotencyKeyReusedException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    /** Says what the order costs now, so that the client can show it and ask again. */
    @ExceptionHandler(PriceChangedException.class)
    ProblemDetail priceChanged(PriceChangedException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setTitle("Price changed");
        problem.setProperty("amount", ex.amount().toPlainString());
        return problem;
    }

    @ExceptionHandler(InterventionRefusedException.class)
    ProblemDetail interventionRefused(InterventionRefusedException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(OrderNotFoundException.class)
    ProblemDetail notFound(OrderNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    /** A request refused before it reached a controller: 401 and 403, which the http-security library reports this way. */
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail refused(ResponseStatusException ex) {
        return ex.getBody();
    }
}
