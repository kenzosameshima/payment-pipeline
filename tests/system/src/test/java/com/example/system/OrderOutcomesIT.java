package com.example.system;

import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.assertj.core.api.Assertions.assertThat;

/** Nothing is broken here: the three ways an order can end. */
@ExtendWith(PipelineExtension.class)
class OrderOutcomesIT {

    @Test
    void anOrderIsPaidAndItsStockHeld(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        String order = orders.place(2, "125.50");

        orders.assertConsistent();
        assertThat(orders.status(order)).isEqualTo("CONFIRMED");
    }

    @Test
    void aRefusedCardRejectsTheOrder(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        // The simulator refuses exactly this amount.
        String order = orders.place(2, "402");

        orders.assertConsistent();
        assertThat(orders.status(order)).isEqualTo("REJECTED");
    }

    @Test
    void missingStockCancelsTheOrderAndReleasesThePayment(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 1);
        String order = orders.place(2, "125.50");

        orders.assertConsistent();
        assertThat(orders.status(order)).isEqualTo("CANCELLED");
    }
}
