package com.example.system;

import com.example.system.support.Database;
import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** One order is one trace, through every service, table and topic, however its work was handed over. */
@ExtendWith(PipelineExtension.class)
class TraceIT {

    @Test
    void everythingDoneForAnOrderIsInOneTrace(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        // The answers are lost, so what the provider is asked is sent again by a scheduled worker.
        pipeline.loseProviderAnswers(2);
        String first = orders.place(1, "12.50");
        String second = orders.place(2, "20.00");
        orders.assertConsistent();

        List<String> firstTrace = traces(pipeline, first);
        List<String> secondTrace = traces(pipeline, second);

        // Commands: authorize, reserve, settle. Events: created, authorized, settled, stock reserved. Operations: two.
        assertThat(firstTrace).hasSize(9).doesNotContainNull();
        assertThat(firstTrace.stream().distinct()).hasSize(1);
        assertThat(secondTrace.stream().distinct()).hasSize(1).doesNotContainAnyElementsOf(firstTrace);
    }

    private static List<String> traces(Pipeline pipeline, String orderId) {
        List<String> traces = new ArrayList<>();
        for (Database database : List.of(pipeline.orderDatabase(), pipeline.paymentDatabase(), pipeline.inventoryDatabase())) {
            traces.addAll(query(database, "SELECT split_part(traceparent, '-', 2) FROM outbox_events "
                    + "WHERE payload::json ->> 'orderId' = :id", orderId));
        }
        traces.addAll(query(pipeline.paymentDatabase(), "SELECT split_part(o.traceparent, '-', 2) FROM provider_operations o "
                + "JOIN payments p ON p.id = o.payment_id WHERE p.order_id = CAST(:id AS UUID)", orderId));
        return traces;
    }

    private static List<String> query(Database database, String sql, String orderId) {
        return database.sql().sql(sql).param("id", orderId).query((rs, row) -> rs.getString(1)).list();
    }
}
