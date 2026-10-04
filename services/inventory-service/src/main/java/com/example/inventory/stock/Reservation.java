package com.example.inventory.stock;

import java.util.UUID;

/** The outcome recorded for an order's request for stock; see ReservationStatus. */
public record Reservation(UUID orderId, ReservationStatus status, String reason) {
}
