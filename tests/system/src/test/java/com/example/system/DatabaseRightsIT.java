package com.example.system;

import com.example.system.support.Database;
import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DataAccessException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What somebody could do who has taken over a service and has its database user. That the services work with it, every other test shows. */
@ExtendWith(PipelineExtension.class)
class DatabaseRightsIT {

    @Test
    void aServiceCanNeitherChangeItsSchemaNorRewriteWhatHappened(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        orders.place(1, "12.50");
        orders.assertConsistent();

        Map<Database, List<String>> refused = Map.of(
                pipeline.orderDatabase(), List.of(
                        "ALTER TABLE orders DISABLE TRIGGER ALL",
                        "DROP TABLE order_status_changes",
                        "TRUNCATE order_status_changes",
                        "DELETE FROM order_status_changes",
                        "UPDATE order_status_changes SET actor = 'somebody else'",
                        "INSERT INTO order_status_changes (order_id, status_after, cause, changed_at) SELECT id, status, 'PLACED', now() FROM orders LIMIT 1",
                        "UPDATE prices SET unit_price = 0.01",
                        "DELETE FROM order_interventions",
                        "DELETE FROM flyway_schema_history",
                        "SET session_replication_role = replica",
                        "CREATE TABLE more (id INT)"),
                pipeline.paymentDatabase(), List.of(
                        "ALTER TABLE payments DISABLE TRIGGER ALL",
                        "DELETE FROM payment_status_changes",
                        "UPDATE payment_refund_requests SET requested_by = 'somebody else'",
                        "CREATE TABLE more (id INT)"),
                pipeline.ledgerDatabase(), List.of(
                        "ALTER TABLE journal_entries DISABLE TRIGGER ALL",
                        "UPDATE journal_postings SET amount = 1",
                        "DELETE FROM journal_entries",
                        "CREATE TABLE more (id INT)"),
                pipeline.inventoryDatabase(), List.of(
                        "ALTER TABLE stock DROP COLUMN reserved",
                        "CREATE TABLE more (id INT)"));

        refused.forEach((database, statements) -> statements.forEach(statement ->
                assertThatThrownBy(() -> database.asTheService().sql(statement).update()).as(statement)
                        .isInstanceOf(DataAccessException.class).rootCause()
                        .message().containsAnyOf("permission denied", "must be owner")));
        assertThat(pipeline.orderDatabase().asTheService().sql("SELECT count(*) FROM order_status_changes").query(Long.class).single())
                .as("reading is allowed").isPositive();
    }
}
