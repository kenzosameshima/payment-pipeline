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

/** A service dies in the middle of its work, without a chance to finish or commit anything, and is started again. */
@ExtendWith(PipelineExtension.class)
class ServiceCrashIT {

    /**
     * The worst moment: the provider has taken the money and the payment service dies before it knows. The restarted
     * service has to get its partitions back and answer within the saga's default timeouts, or orders are cancelled.
     */
    @Test
    void ordersSurviveACrashOfThePaymentService(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 100);
        Database payments = pipeline.paymentDatabase();
        long before = payments.count("SELECT count(*) FROM payments WHERE status IN ('AUTHORIZED', 'SETTLED')");
        orders.placeMany(15);
        await("the payments to be authorized").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50)).until(() ->
                payments.count("SELECT count(*) FROM payments WHERE status IN ('AUTHORIZED', 'SETTLED')") == before + 15);

        // The captures come next, and their answers are lost, so the service is left not knowing for at least 0.5 s.
        pipeline.loseProviderAnswers(10);
        await("a capture the service has not heard about").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                .until(() -> !capturedWithoutTheServiceKnowing(pipeline).isEmpty());
        pipeline.paymentService().kill();

        assertThat(capturedWithoutTheServiceKnowing(pipeline)).as("payments taken but not recorded at the crash").isNotEmpty();
        orders.placeMany(5);
        pipeline.paymentService().start();

        orders.assertConsistent();
        assertThat(orders.statuses()).isEqualTo(Map.of("CONFIRMED", 20L));
    }

    @Test
    void ordersFinishAfterACrashOfTheOrderService(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 100);
        Database database = pipeline.orderDatabase();
        orders.placeMany(20);
        await("a saga to be under way").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).until(() ->
                database.count("SELECT count(*) FROM orders WHERE status IN ('AWAITING_STOCK', 'AWAITING_SETTLEMENT')") > 0);
        pipeline.orderService().kill();

        assertThat(database.count("SELECT count(*) FROM orders WHERE status LIKE 'AWAITING%'")).as("orders left halfway").isPositive();
        pipeline.orderService().start();
        pipeline.orderService().awaitReady();

        orders.assertConsistent();
    }

    private static List<String> capturedWithoutTheServiceKnowing(Pipeline pipeline) {
        return pipeline.paymentDatabase().sql()
                .sql("SELECT payment_id::text FROM provider_operations WHERE kind = 'CAPTURE' AND status = 'PENDING' AND attempts > 0")
                .query(String.class).list().stream()
                .filter(payment -> pipeline.atProvider(payment).path("captures").asInt() == 1)
                .toList();
    }
}
