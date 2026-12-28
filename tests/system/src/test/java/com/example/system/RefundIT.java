package com.example.system;

import com.example.system.support.Database;
import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** An operator gives the money back. It must be given back once, whatever breaks meanwhile. */
@ExtendWith(PipelineExtension.class)
class RefundIT {

    @Test
    void aConfirmedOrderIsRefundedAndItsStockReturned(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        String returned = orders.place(2, "125.50");
        String kept = orders.place(3, "81");
        orders.assertConsistent();

        orders.refund(returned);

        orders.assertConsistent();
        assertThat(orders.status(returned)).isEqualTo("CANCELLED");
        assertThat(orders.status(kept)).isEqualTo("CONFIRMED");
    }

    /** The provider has given the money back, its answers are lost, and the payment service dies before it knows. */
    @Test
    void refundsSurviveLostAnswersAndACrashOfThePaymentService(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 100);
        List<String> ids = orders.placeMany(10);
        orders.assertConsistent();
        assertThat(orders.statuses()).isEqualTo(Map.of("CONFIRMED", 10L));

        pipeline.loseProviderAnswers(10);
        ids.forEach(orders::refund);
        await("a refund the service has not heard about").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                .until(() -> !unanswered(pipeline, "REFUND", "refunds").isEmpty());
        pipeline.paymentService().kill();
        assertThat(unanswered(pipeline, "REFUND", "refunds")).as("payments refunded but not recorded at the crash").isNotEmpty();
        pipeline.paymentService().start();

        orders.assertConsistent();
    }

    /**
     * The order that could not be saved before there were refunds. The payment service is down, nobody knows whether the money
     * was taken, and an operator cancels the order. It was taken, so the void is refused, and only a refund is left.
     */
    @Test
    void anOrderCancelledAfterItsMoneyWasTakenIsRefunded(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        Database payments = pipeline.paymentDatabase();
        long before = payments.count("SELECT count(*) FROM payments WHERE status = 'AUTHORIZED'");
        String order = orders.place(2, "125.50");
        await("the payment to be authorized").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(5))
                .until(() -> payments.count("SELECT count(*) FROM payments WHERE status = 'AUTHORIZED'") > before);
        pipeline.loseProviderAnswers(3);
        await("a capture the service has not heard about").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                .until(() -> !unanswered(pipeline, "CAPTURE", "captures").isEmpty());
        pipeline.paymentService().kill();
        // The saga would ask for the settlement for two minutes. This is how it stands after that.
        pipeline.orderDatabase().sql().sql("UPDATE orders SET attempts = 1000, deadline_at = now() WHERE id = :id::uuid AND status = 'AWAITING_SETTLEMENT'")
                .param("id", order).update();
        awaitNeedsAttention(orders, order);
        pipeline.cancelOrder(order, "The customer does not want to wait");
        assertThat(orders.status(order)).as("not closed while nobody knows about the money").isEqualTo("CANCELLING");
        pipeline.paymentService().start();

        awaitNeedsAttention(orders, order);
        orders.refund(order);

        orders.assertConsistent();
    }

    private static void awaitNeedsAttention(Orders orders, String order) {
        await("the order to need a person").atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200))
                .until(() -> orders.status(order).equals("NEEDS_ATTENTION"));
    }

    /** Payments whose operation the provider has carried out, while the service still waits for the answer. */
    private static List<String> unanswered(Pipeline pipeline, String kind, String count) {
        return pipeline.paymentDatabase().sql()
                .sql("SELECT payment_id::text FROM provider_operations WHERE kind = :kind AND status = 'PENDING' AND attempts > 0")
                .param("kind", kind).query(String.class).list().stream()
                .filter(payment -> pipeline.atProvider(payment).path(count).asInt() == 1)
                .toList();
    }
}
