package com.example.orders.order;

/** An operator asked for something the order's state does not allow. */
public class InterventionRefusedException extends RuntimeException {

    public InterventionRefusedException(String message) {
        super(message);
    }
}
