package com.example.payments.service;

import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.support.Commands;
import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a payment went through can be told afterwards, by whom and why, and nobody can rewrite it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false", "payments.provider.worker.enabled=false"})
@Import(PostgresTestConfig.class)
class PaymentHistoryTest {

    @Autowired
    private PaymentCommandHandler commands;
    @Autowired
    private ProviderWorker worker;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void whoMovedMoneyOverHttpIsKept() {
        PaymentApi colleague = new PaymentApi(as(http, "otto", "payments:operate"));
        PaymentApi operator = new PaymentApi(as(http, "olga", "payments:operate"));
        String id = OrderlessPayments.create(jdbc);
        colleague.authorize(id, key());
        operator.settle(id, key());
        operator.refund(id, key());

        assertThat(history(UUID.fromString(id))).containsExactly(
                "- > CREATED: HTTP by mary",
                "CREATED > AUTHORIZED: PROVIDER_ANSWER by otto",
                "AUTHORIZED > SETTLED: PROVIDER_ANSWER by olga",
                "SETTLED > REFUNDED: PROVIDER_ANSWER by olga");
    }

    @Test
    void anOrdersPaymentNamesTheCommandAndTheProvidersAnswer() {
        UUID order = UUID.randomUUID();
        var authorize = Commands.authorize(order, "10", "USD");
        commands.handle(authorize);
        worker.runReady();
        commands.handle(Commands.settle(order));
        worker.runReady();
        UUID id = paymentOf(order);

        assertThat(history(id)).containsExactly(
                "- > CREATED: AUTHORIZE_PAYMENT by -",
                "CREATED > AUTHORIZED: PROVIDER_ANSWER by -",
                "AUTHORIZED > SETTLED: PROVIDER_ANSWER by -");
        assertThat(jdbc.queryForObject("SELECT cause_id FROM payment_status_changes WHERE payment_id = ? AND status_after = 'CREATED'", String.class, id))
                .isEqualTo(authorize.commandId().toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_status_changes c JOIN provider_operations o ON o.id::text = c.cause_id WHERE c.payment_id = ?",
                Long.class, id)).as("the operations that were answered").isEqualTo(2);
    }

    @Test
    void bothStepsOfAPaymentDeclinedAtOnceAreKept() {
        UUID order = UUID.randomUUID();

        commands.handle(Commands.authorize(order, "1000000", "USD"));

        assertThat(history(paymentOf(order))).containsExactly("- > CREATED: AUTHORIZE_PAYMENT by -", "CREATED > DECLINED: AUTHORIZE_PAYMENT by -");
        assertThat(jdbc.queryForObject("SELECT reason FROM payment_status_changes WHERE payment_id = ? AND status_after = 'DECLINED'", String.class, paymentOf(order)))
                .isNotBlank();
    }

    @Test
    void whatIsWrittenStaysAndAChangeByHandShows() {
        UUID order = UUID.randomUUID();
        commands.handle(Commands.authorize(order, "10", "USD"));

        jdbc.update("UPDATE payments SET status = 'SETTLED' WHERE order_id = ?", order);

        assertThat(history(paymentOf(order))).last().asString().startsWith("CREATED > SETTLED: DATABASE by ").doesNotEndWith("by -");
        for (String change : List.of("DELETE FROM payment_status_changes", "UPDATE payment_status_changes SET actor = 'x'", "TRUNCATE payment_status_changes",
                "DELETE FROM payment_refund_requests", "TRUNCATE payment_refund_requests")) {
            assertThatThrownBy(() -> jdbc.execute(change)).as(change).isInstanceOf(DataAccessException.class).hasMessageContaining("only ever added to");
        }
    }

    @Test
    void whatIsPaidStays() {
        UUID order = UUID.randomUUID();
        commands.handle(Commands.authorize(order, "10", "USD"));
        UUID payment = paymentOf(order);
        String orderless = OrderlessPayments.create(jdbc);

        for (String change : List.of("amount = 0.01", "currency = 'JPY'", "order_id = gen_random_uuid()", "order_id = NULL", "merchant_reference = 'another'",
                "status = 'SETTLED', amount = 0.01")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE payments SET " + change + " WHERE id = ?", payment)).as(change)
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("cannot be changed");
        }
        assertThatThrownBy(() -> jdbc.update("UPDATE payments SET order_id = gen_random_uuid() WHERE id = ?::uuid", orderless))
                .as("a payment for no order does not become an order's").hasMessageContaining("cannot be changed");
    }

    @Test
    void operatorsReadIt() {
        String id = OrderlessPayments.create(jdbc);
        String path = "/api/v1/payments/" + id + "/history";

        ResponseEntity<String> read = as(http, "olga", "payments:operate").getForEntity(path, String.class);

        assertThat(read.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(read.getBody(), "$[*].actor")).containsExactly("mary");
        assertThat(as(http, "mary", "orders:operate").getForEntity(path, String.class).getStatusCode().value()).isEqualTo(403);
        assertThat(as(http, "olga", "payments:operate").getForEntity("/api/v1/payments/" + UUID.randomUUID() + "/history", String.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    private UUID paymentOf(UUID order) {
        return jdbc.queryForObject("SELECT id FROM payments WHERE order_id = ?", UUID.class, order);
    }

    private List<String> history(UUID id) {
        return jdbc.queryForList("""
                SELECT coalesce(status_before, '-') || ' > ' || status_after || ': ' || cause || ' by ' || coalesce(actor, '-')
                FROM payment_status_changes WHERE payment_id = ? ORDER BY id""", String.class, id);
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }
}
