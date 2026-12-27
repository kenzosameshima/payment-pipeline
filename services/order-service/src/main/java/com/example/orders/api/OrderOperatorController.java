package com.example.orders.api;

import com.example.httpsecurity.Caller;
import com.example.orders.order.Intervention;
import com.example.orders.order.OrderService;
import com.example.orders.order.OrderStatus;
import com.example.orders.saga.OrderSaga;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** What a person does about the orders the saga has given up on (NEEDS_ATTENTION). For operators only: see AccessConfig. */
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

    /** Closes the order by hand, after a person has checked what happened to its payment. It moves no money. */
    @PostMapping("/{id}/resolve")
    public OrderResponse resolve(Caller caller, @PathVariable UUID id, @Valid @RequestBody ResolveRequest request) {
        saga.resolve(id, OrderStatus.valueOf(request.status()), caller.subject(), request.note());
        return orders.get(caller, id);
    }

    /** What operators did to the order, oldest first. */
    @GetMapping("/{id}/interventions")
    public List<Intervention> interventions(@PathVariable UUID id) {
        return orders.interventions(id);
    }
}
