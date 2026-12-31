package com.example.orders.api;

import com.example.httpsecurity.Caller;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.UUID;

// No class-level @Validated: Spring MVC validates the constraints on controller parameters itself and answers 400.
// With @Validated the check moves to an AOP proxy that throws ConstraintViolationException, which becomes a 500.
@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private static final String PRINTABLE = "[\\x20-\\x7E]*";

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    /**
     * Places an order. The answer is 202 Accepted: the order is taken and its saga has started, but it is not
     * confirmed yet; poll {@code GET /api/v1/orders/{id}} for its status. Retrying with the same Idempotency-Key and
     * the same body returns the same order. The order belongs to the caller.
     */
    @PostMapping
    public ResponseEntity<OrderResponse> place(Caller caller, @Valid @RequestBody CreateOrderRequest request,
                                               @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128)
                                               @Pattern(regexp = PRINTABLE, message = "an idempotency key is printable ASCII text") String idempotencyKey) {
        OrderResponse order = orders.place(caller, request, idempotencyKey);
        return ResponseEntity.accepted().location(URI.create("/api/v1/orders/" + order.id())).body(order);
    }

    @GetMapping("/{id}")
    public OrderResponse get(Caller caller, @PathVariable UUID id) {
        return orders.get(caller, id);
    }

    /** The most recent orders in a status, whoever placed them, for example {@code ?status=NEEDS_ATTENTION} to find what needs a person. */
    @GetMapping
    public List<OrderResponse> list(@RequestParam OrderStatus status, @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        return orders.listByStatus(status, limit);
    }
}
