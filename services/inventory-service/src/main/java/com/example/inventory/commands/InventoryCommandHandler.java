package com.example.inventory.commands;

import com.example.inventory.events.InventoryEventType;
import com.example.inventory.events.InventoryEvents;
import com.example.inventory.stock.InventoryRepository;
import com.example.inventory.stock.Item;
import com.example.inventory.stock.Reservation;
import com.example.inventory.stock.ReservationStatus;
import com.example.inventory.stock.StockLevel;
import com.example.messaging.MessagingTime;
import com.example.messaging.consumer.ProcessedMessages;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Applies a command from the order service, exactly once, however many times it is delivered.
 *
 * The claim on the command id, the stock change and the event for it commit in one transaction. If anything
 * fails after the claim, it rolls back with the rest, so a retry can still apply the command; if it succeeds, a
 * duplicate finds the claim and does nothing.
 *
 * Reserving is all or nothing: the stock rows of every SKU are locked in SKU order, checked together, and
 * changed only if every line can be met, so two orders contending for the same stock can neither deadlock nor
 * oversell. Releasing always answers, even when there is nothing to give back, and leaves a tombstone so that a
 * reservation request arriving after its own cancellation does nothing.
 *
 * Commands are idempotent by state too. Reserving for an order that already has an answer changes nothing and is
 * ignored: the sender does not retry a reservation, it compensates. Releasing is retried, so it always answers: a
 * release for an order that is already released changes nothing and acknowledges again, which lets a sender that
 * missed the first acknowledgement converge instead of waiting for ever. The extra acknowledgement is harmless.
 */
@Service
public class InventoryCommandHandler {

    public enum Outcome {
        RESERVED,
        /** There was not enough stock; a failure event was published. */
        REJECTED,
        RELEASED,
        /** The order already has the outcome the command asks for; nothing changed. A release is acknowledged again. */
        ALREADY_DONE,
        /** This exact command was applied before; nothing changed. */
        DUPLICATE
    }

    /** reservations.reason is VARCHAR(500); an order can be short of more SKUs than fit. */
    private static final int MAX_REASON_LENGTH = 500;

    private final ProcessedMessages processedMessages;
    private final InventoryRepository inventory;
    private final InventoryEvents events;

    public InventoryCommandHandler(ProcessedMessages processedMessages, InventoryRepository inventory, InventoryEvents events) {
        this.processedMessages = processedMessages;
        this.inventory = inventory;
        this.events = events;
    }

    @Transactional
    public Outcome handle(InventoryCommand command) {
        if (!processedMessages.claim(command.commandId())) {
            return Outcome.DUPLICATE;
        }
        return switch (command.type()) {
            case RESERVE_STOCK -> reserve(command);
            case RELEASE_STOCK -> release(command);
        };
    }

    private Outcome reserve(InventoryCommand command) {
        if (inventory.findReservation(command.orderId()).isPresent()) {
            // Reserved, rejected or already released: whichever it was, the order has had its answer.
            return Outcome.ALREADY_DONE;
        }

        List<Item> items = command.items();
        Map<String, StockLevel> levels = lock(items);
        List<String> shortages = shortages(items, levels);
        OffsetDateTime now = MessagingTime.now();

        if (!shortages.isEmpty()) {
            String reason = limit("Insufficient stock: " + String.join("; ", shortages));
            inventory.insertReservation(command.orderId(), ReservationStatus.REJECTED, reason, now);
            events.record(InventoryEventType.STOCK_RESERVATION_FAILED, command.orderId(), items, reason);
            return Outcome.REJECTED;
        }

        for (Item item : items) {
            inventory.hold(item.sku(), item.quantity(), now);
        }
        inventory.insertReservation(command.orderId(), ReservationStatus.RESERVED, null, now);
        inventory.insertItems(command.orderId(), items);
        events.record(InventoryEventType.STOCK_RESERVED, command.orderId(), items, null);
        return Outcome.RESERVED;
    }

    private Outcome release(InventoryCommand command) {
        OffsetDateTime now = MessagingTime.now();
        Optional<Reservation> existing = inventory.findReservation(command.orderId());

        if (existing.isEmpty()) {
            // Cancelled before it ever asked for stock: record that, so a late reservation request does nothing.
            inventory.insertReservation(command.orderId(), ReservationStatus.RELEASED, "Released before any reservation", now);
            events.record(InventoryEventType.STOCK_RELEASED, command.orderId(), List.of(), null);
            return Outcome.RELEASED;
        }

        switch (existing.get().status()) {
            case RESERVED -> {
                List<Item> held = inventory.reservedItems(command.orderId());
                lock(held);
                for (Item item : held) {
                    inventory.giveBack(item.sku(), item.quantity(), now);
                }
                inventory.updateReservation(command.orderId(), ReservationStatus.RELEASED, now);
                events.record(InventoryEventType.STOCK_RELEASED, command.orderId(), held, null);
                return Outcome.RELEASED;
            }
            case REJECTED -> {
                // Nothing was held, but whoever asked for the release is waiting to be told it is done.
                inventory.updateReservation(command.orderId(), ReservationStatus.RELEASED, now);
                events.record(InventoryEventType.STOCK_RELEASED, command.orderId(), List.of(), null);
                return Outcome.RELEASED;
            }
            default -> {
                // Already released: nothing to give back, but the sender may have missed the first acknowledgement.
                events.record(InventoryEventType.STOCK_RELEASED, command.orderId(), inventory.reservedItems(command.orderId()), null);
                return Outcome.ALREADY_DONE;
            }
        }
    }

    private Map<String, StockLevel> lock(List<Item> items) {
        List<String> skus = items.stream().map(Item::sku).toList();
        return inventory.lockStock(skus).stream().collect(Collectors.toMap(StockLevel::sku, Function.identity()));
    }

    private static List<String> shortages(List<Item> items, Map<String, StockLevel> levels) {
        List<String> shortages = new ArrayList<>();
        for (Item item : items) {
            StockLevel level = levels.get(item.sku());
            if (level == null) {
                shortages.add(item.sku() + " (not stocked)");
            } else if (level.available() < item.quantity()) {
                shortages.add(item.sku() + " (requested " + item.quantity() + ", available " + level.available() + ")");
            }
        }
        return shortages;
    }

    private static String limit(String reason) {
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH - 1) + "…";
    }
}
