package com.example.system;

import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** One service's database dies while the other services keep sending it work. */
@ExtendWith(PipelineExtension.class)
class DatabaseOutageIT {

    private static final String ATTEMPT_FAILURES = "messaging_consumer_attempt_failures_total";

    /** The first try and the 5 retries of messaging.consumer.retry: after these, any other failure is dead-lettered. */
    private static final int ATTEMPTS_BEFORE_A_DEAD_LETTER = 6;

    @Test
    void commandsWaitForThePaymentDatabaseInsteadOfBeingDeadLettered(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 100);
        double failuresBefore = failedAttempts(pipeline);
        orders.placeMany(5);

        pipeline.paymentDatabase().kill();
        orders.placeMany(5);
        await("a command to fail more often than others may").atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(200))
                .until(() -> failedAttempts(pipeline) >= failuresBefore + ATTEMPTS_BEFORE_A_DEAD_LETTER);
        // The orders above may have waited longer than the saga does; this one has not, so it must be confirmed.
        String late = orders.place(1, "99.99");
        pipeline.paymentDatabase().start();

        orders.assertConsistent();
        assertThat(orders.status(late)).isEqualTo("CONFIRMED");
    }

    private static double failedAttempts(Pipeline pipeline) {
        return pipeline.metric(pipeline.paymentService(), ATTEMPT_FAILURES, "topic=\"payment.commands\"");
    }
}
