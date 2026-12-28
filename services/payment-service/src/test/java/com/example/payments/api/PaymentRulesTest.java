package com.example.payments.api;

import com.example.payments.commands.PaymentCommand;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.provider.ProviderWorker;
import com.example.payments.support.Commands;
import com.example.payments.support.OrderlessPayments;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;

/** The rules a payment obeys when it is moved over HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false",
        "payments.provider.worker.enabled=false"})
@Import(PostgresTestConfig.class)
class PaymentRulesTest {

    /** Sends every request with a token that may do everything; who may do what is in PaymentAccessTest. */
    private TestRestTemplate http;

    @Autowired
    private PaymentCommandHandler commands;

    @Autowired
    private ProviderWorker worker;

    @Autowired
    private JdbcTemplate jdbc;

    private PaymentApi api;

    @Autowired
    void callAsSomebodyWhoMayDoEverything(TestRestTemplate anonymous) {
        http = as(anonymous, "olga", "payments:operate", "metrics:read");
    }

    @BeforeEach
    void setUp() {
        api = new PaymentApi(http);
    }

    @Test
    void authorizingAnAmountOverTheLimitDeclinesThePayment() {
        String atTheLimit = OrderlessPayments.create(jdbc, "ORDER-1", "10000.00", "USD");
        String overTheLimit = OrderlessPayments.create(jdbc, "ORDER-2", "10000.01", "USD");

        assertThat(status(api.authorize(atTheLimit, key()))).isEqualTo("AUTHORIZED");
        assertThat(status(api.authorize(overTheLimit, key()))).isEqualTo("DECLINED");
        assertThat(api.settle(overTheLimit, key()).getStatusCode().value()).as("a declined payment cannot be settled").isEqualTo(422);
    }

    /** The merchant reference was free text, so a caller may have written an order's id in it. */
    @Test
    void aPaymentWithoutAnOrderNeverStandsInForAnOrdersPayment() {
        UUID orderId = UUID.randomUUID();
        String cheap = OrderlessPayments.create(jdbc, orderId.toString(), "0.01", "USD");
        api.authorize(cheap, key());

        assertThat(handle(Commands.authorize(orderId, "500", "USD"))).isEqualTo(Outcome.REQUESTED);
        assertThat(handle(Commands.settle(orderId))).isEqualTo(Outcome.REQUESTED);

        assertThat(events("PaymentSettled", orderId)).singleElement().satisfies(event -> {
            assertThat(JsonPath.<String>read(event, "$.amount")).isEqualTo("500.0000");
            assertThat(JsonPath.<String>read(event, "$.orderId")).isEqualTo(orderId.toString());
        });
        assertThat(events("PaymentAuthorized", orderId)).filteredOn(event -> event.contains(cheap))
                .as("nothing says it is the order's").singleElement().asString().doesNotContain("orderId");
    }

    @Test
    void anOrdersPaymentCannotBeMovedOverHttp() {
        UUID orderId = UUID.randomUUID();
        handle(Commands.authorize(orderId, "500", "USD"));
        String paymentId = JsonPath.read(events("PaymentAuthorized", orderId).get(0), "$.paymentId");

        for (ResponseEntity<String> response : List.of(api.settle(paymentId, key()), api.authorize(paymentId, key()), api.refund(paymentId, key()))) {
            assertThat(response.getStatusCode().value()).isEqualTo(409);
            assertThat(JsonPath.<String>read(response.getBody(), "$.errorCode")).isEqualTo("PAYMENT_BELONGS_TO_ORDER");
        }

        assertThat(events("PaymentSettled", orderId)).isEmpty();
        assertThat(handle(Commands.settle(orderId))).as("the order still can").isEqualTo(Outcome.REQUESTED);
        assertThat(api.refund(paymentId, key()).getBody()).as("nor once it is settled").contains("PAYMENT_BELONGS_TO_ORDER");
        assertThat(handle(Commands.refund(orderId))).isEqualTo(Outcome.REQUESTED);
    }

    @Test
    void refundsASettledPaymentAndKeepsWhoAskedAndWhy() {
        String paymentId = OrderlessPayments.create(jdbc);
        api.authorize(paymentId, key());
        api.settle(paymentId, key());

        assertThat(status(api.refund(paymentId, key(), "Broken on arrival"))).isEqualTo("REFUNDED");

        assertThat(refundRequests(paymentId)).singleElement().satisfies(request -> {
            assertThat(request.get("requested_by")).isEqualTo("olga");
            assertThat(request.get("reason")).isEqualTo("Broken on arrival");
            assertThat(request.get("requested_at")).isNotNull();
        });
    }

    @Test
    void refusesToRefundAPaymentThatIsNotSettled() {
        String paymentId = OrderlessPayments.create(jdbc);
        assertNotRefundable(api.refund(paymentId, key()), "Only SETTLED payments can be refunded");
        api.authorize(paymentId, key());
        assertNotRefundable(api.refund(paymentId, key()), "Only SETTLED payments can be refunded");
        assertThat(refundRequests(paymentId)).isEmpty();
        api.settle(paymentId, key());
        api.refund(paymentId, key());
        assertNotRefundable(api.refund(paymentId, key()), "Only SETTLED payments can be refunded");

        assertThat(api.refund(UUID.randomUUID().toString(), key()).getStatusCode().value()).as("no such payment").isEqualTo(404);
    }

    @Test
    void aRefundNeedsAReasonThatFits() {
        String paymentId = OrderlessPayments.create(jdbc);
        api.authorize(paymentId, key());
        api.settle(paymentId, key());

        for (String reason : List.of("", "  ", "x".repeat(501))) {
            ResponseEntity<String> response = api.refund(paymentId, key(), reason);
            assertThat(response.getStatusCode().value()).isEqualTo(400);
            assertThat(JsonPath.<String>read(response.getBody(), "$.errorCode")).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(refundRequests(paymentId)).isEmpty();
        assertThat(status(api.refund(paymentId, key(), "x".repeat(500)))).isEqualTo("REFUNDED");
    }

    private static void assertNotRefundable(ResponseEntity<String> response, String why) {
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(response.getBody(), "$.errorCode")).isEqualTo("PAYMENT_NOT_REFUNDABLE");
        assertThat(JsonPath.<List<String>>read(response.getBody(), "$.details")).containsExactly(why);
    }

    private List<Map<String, Object>> refundRequests(String paymentId) {
        return jdbc.queryForList("SELECT * FROM payment_refund_requests WHERE payment_id = ?::uuid", paymentId);
    }

    private List<String> events(String type, UUID merchantReference) {
        return jdbc.queryForList("SELECT payload FROM outbox_events WHERE event_type = ? AND payload LIKE ? ORDER BY id",
                String.class, type, "%\"merchantReference\":\"" + merchantReference + "\"%");
    }

    private static String status(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JsonPath.read(response.getBody(), "$.status");
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }

    /** Applies the command, and then whatever it asked of the payment provider. */
    private Outcome handle(PaymentCommand command) {
        Outcome outcome = commands.handle(command);
        while (worker.runReady() > 0) {
            // until the provider has answered everything
        }
        return outcome;
    }
}
