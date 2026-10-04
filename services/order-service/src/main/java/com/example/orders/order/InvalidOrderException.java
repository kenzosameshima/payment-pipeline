package com.example.orders.order;

/** The request is well formed but cannot be an order (for example the lines of one SKU add up to too much). */
public class InvalidOrderException extends RuntimeException {

    public InvalidOrderException(String message) {
        super(message);
    }
}
