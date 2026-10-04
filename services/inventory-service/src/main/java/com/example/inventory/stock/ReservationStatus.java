package com.example.inventory.stock;

public enum ReservationStatus {
    /** The stock is held for the order. */
    RESERVED,
    /** There was not enough stock; nothing was held. */
    REJECTED,
    /** The hold was given back, or the order was cancelled before it held anything. */
    RELEASED
}
