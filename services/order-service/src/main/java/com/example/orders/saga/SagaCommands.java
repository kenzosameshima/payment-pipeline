package com.example.orders.saga;

import com.example.messaging.outbox.OutboxWriter;
import com.example.orders.order.Order;
import com.example.orders.order.OrderItem;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * The commands the saga sends to the payment and inventory services. Each is written to the outbox in the
 * transaction that decided to send it, so a command goes out if and only if the state change that justified it
 * committed. Every command gets a fresh id, so a retry is a new command the participant applies again (they are
 * idempotent by state), while a redelivery of one command is absorbed by the participant's record of applied ids.
 * They are keyed by order id, so a participant applies the commands of one order in the order they were sent: a
 * compensation can never overtake the step it undoes.
 */
@Service
public class SagaCommands {

    public static final String PAYMENT_COMMANDS = "payment.commands";
    public static final String INVENTORY_COMMANDS = "inventory.commands";

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PaymentCommandPayload(UUID commandId, String commandType, UUID orderId, String amount, String currency) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InventoryCommandPayload(UUID commandId, String commandType, UUID orderId, List<OrderItem> items) {
    }

    private final OutboxWriter outbox;

    public SagaCommands(OutboxWriter outbox) {
        this.outbox = outbox;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void authorizePayment(Order order) {
        UUID id = UUID.randomUUID();
        outbox.record(id, PAYMENT_COMMANDS, order.id(), "AuthorizePayment",
                new PaymentCommandPayload(id, "AuthorizePayment", order.id(), order.amount().toPlainString(), order.currency()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void settlePayment(Order order) {
        paymentCommand(order, "SettlePayment");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void voidPayment(Order order) {
        paymentCommand(order, "VoidPayment");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void refundPayment(Order order) {
        paymentCommand(order, "RefundPayment");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveStock(Order order, List<OrderItem> items) {
        UUID id = UUID.randomUUID();
        outbox.record(id, INVENTORY_COMMANDS, order.id(), "ReserveStock",
                new InventoryCommandPayload(id, "ReserveStock", order.id(), items));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseStock(Order order) {
        UUID id = UUID.randomUUID();
        outbox.record(id, INVENTORY_COMMANDS, order.id(), "ReleaseStock",
                new InventoryCommandPayload(id, "ReleaseStock", order.id(), null));
    }

    private void paymentCommand(Order order, String type) {
        UUID id = UUID.randomUUID();
        outbox.record(id, PAYMENT_COMMANDS, order.id(), type, new PaymentCommandPayload(id, type, order.id(), null, null));
    }
}
