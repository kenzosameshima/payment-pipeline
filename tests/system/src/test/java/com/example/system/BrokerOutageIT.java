package com.example.system;

import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The broker dies with orders under way and more coming in, and comes back with what it had acknowledged. */
@ExtendWith(PipelineExtension.class)
class BrokerOutageIT {

    private static final String PUBLISH_FAILURES = "outbox_publish_failures_total";

    @Test
    void ordersAreAcceptedWhileTheBrokerIsDownAndFinishAfterwards(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 100);
        double failuresBefore = pipeline.metric(pipeline.orderService(), PUBLISH_FAILURES, "");
        orders.placeMany(5);

        pipeline.broker().kill();
        String duringTheOutage = orders.placeMany(10).getLast();
        // Down for long enough that the order service has tried to publish and could not.
        await("a failed publish").atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200)).until(() ->
                pipeline.metric(pipeline.orderService(), PUBLISH_FAILURES, "") > failuresBefore);
        assertThat(orders.status(duringTheOutage)).isEqualTo("AWAITING_PAYMENT");
        pipeline.broker().start();

        orders.assertConsistent();
    }
}
