package com.example.inventory.events;

/**
 * Event names on the wire (the {@code event-type} header and the {@code eventType} payload field). They are a
 * contract with consumers: rename the constants freely, never the wire names.
 */
public enum InventoryEventType {

    /** The stock for the order is held. */
    STOCK_RESERVED("StockReserved"),
    /** There was not enough stock; nothing is held and the payload says why. */
    STOCK_RESERVATION_FAILED("StockReservationFailed"),
    /** The order's hold was given back (or there was nothing to give back). The acknowledgement of a ReleaseStock. */
    STOCK_RELEASED("StockReleased");

    private final String wireName;

    InventoryEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
