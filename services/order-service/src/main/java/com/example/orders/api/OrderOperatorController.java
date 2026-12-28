package com.example.orders.api;

import com.example.httpsecurity.Caller;
import com.example.orders.order.Intervention;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.order.OrderStatusChanges;
import com.example.orders.saga.OrderSaga;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * What a person does about the orders the saga has given up on (NEEDS_ATTENTION), the refund of a paid one, and the export of
 * all orders. For operators only: see AccessConfig.
 */
@RestController
@RequestMapping("/api/v1/orders")
public class OrderOperatorController {

    private final OrderSaga saga;
    private final OrderService orders;

    public OrderOperatorController(OrderSaga saga, OrderService orders) {
        this.saga = saga;
        this.orders = orders;
    }

    /** Asks again for what was left unanswered. The answer is the order as it is now: waiting again. */
    @PostMapping("/{id}/retry")
    public OrderResponse retry(Caller caller, @PathVariable UUID id, @Valid @RequestBody RetryRequest request) {
        saga.retry(id, caller.subject(), request.note());
        return orders.get(caller, id);
    }

    /**
     * Confirms or cancels the order because a person has decided so. The answer is the order as it is now: cancelling one
     * whose payment may still be taken undoes it first, so the order is CANCELLING until the payment is voided and the stock
     * released.
     */
    @PostMapping("/{id}/resolve")
    public OrderResponse resolve(Caller caller, @PathVariable UUID id, @Valid @RequestBody ResolveRequest request) {
        saga.resolve(id, OrderStatus.valueOf(request.status()), caller.subject(), request.note());
        return orders.get(caller, id);
    }

    /**
     * Gives the customer the money back and takes the stock back. The answer is the order as it is now: CANCELLING until both
     * are confirmed.
     */
    @PostMapping("/{id}/refund")
    public OrderResponse refund(Caller caller, @PathVariable UUID id, @Valid @RequestBody RefundRequest request) {
        saga.refund(id, caller.subject(), request.note());
        return orders.get(caller, id);
    }

    /**
     * Every order, for the reconciliation: a page of them by id, strictly after the given one. The caller passes the last id
     * it got to read on, until a page is empty. An order placed meanwhile may be on a page already read; a later run sees it.
     */
    @GetMapping("/export")
    public List<OrderExportRow> export(@RequestParam(required = false) UUID after,
                                       @RequestParam(defaultValue = "500") @Min(1) @Max(500) int limit) {
        return orders.export(after, limit);
    }

    /** Every status the order has had and what changed it, oldest first. */
    @GetMapping("/{id}/history")
    public List<OrderStatusChanges.Change> history(@PathVariable UUID id) {
        return orders.history(id);
    }

    /** What operators did to the order, oldest first. */
    @GetMapping("/{id}/interventions")
    public List<Intervention> interventions(@PathVariable UUID id) {
        return orders.interventions(id);
    }
}
