package com.example.payments.provider;

import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.domain.Payment;
import com.example.payments.provider.ProviderOperation.Kind;
import com.example.payments.repository.PaymentRepository;
import com.example.payments.support.Commands;
import com.example.payments.support.PaymentApi;
import com.example.payments.support.PostgresTestConfig;
import com.example.provider.Fault;
import com.example.provider.ProviderSimulator;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.httpsecurity.test.TestTokens.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * What happens to the money when the payment provider fails. The provider is the simulator, over real HTTP, and the
 * worker runs only when a test says so.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false", "payments.provider.worker.enabled=false"})
@Import(PostgresTestConfig.class)
class ProviderFailureTest {

    @Autowired
    private PaymentCommandHandler commands;
    @Autowired
    private ProviderWorker worker;
    @Autowired
    private ProviderOperations operations;
    @Autowired
    private PaymentRepository payments;
    @Autowired
    private ProviderSimulator provider;
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private JdbcTemplate jdbc;
    @MockitoSpyBean
    private ProviderClient client;

    private final UUID orderId = UUID.randomUUID();
    private PaymentApi api;

    @BeforeEach
    void setUp() {
        api = new PaymentApi(as(http, "olga", "payments:write", "payments:operate"));
    }

    // ---- the answer is lost ------------------------------------------------------------------------------------

    @Test
    void aSettlementWhoseAnswerWasLostIsAskedAgainAndTakesTheMoneyOnce() {
        authorized();
        commands.handle(Commands.settle(orderId));
        provider.failNext(Fault.LOSE_RESPONSE);

        worker.runReady();

        assertThat(held("status")).as("the provider took the money").isEqualTo("CAPTURED");
        assertThat(status()).as("and this service does not know").isEqualTo("AUTHORIZED");
        assertThat(commands.handle(Commands.settle(orderId))).as("the saga's retry adds nothing").isEqualTo(Outcome.IN_PROGRESS);

        runWhatIsPending();

        assertThat(status()).isEqualTo("SETTLED");
        assertThat(held("captures")).isEqualTo(1);
        assertThat(events()).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    @Test
    void aProcessThatDiesBetweenTheCallAndItsRecordAsksAgainAndTakesTheMoneyOnce() {
        authorized();
        commands.handle(Commands.settle(orderId));
        ProviderOperation taken = operations.claimReady(1, Duration.ofSeconds(15)).get(0);
        client.send(taken, payment()); // and nothing is recorded: the process is gone

        assertThat(worker.runReady()).as("the operation is still leased to the dead process").isZero();
        runWhatIsPending();

        assertThat(status()).isEqualTo("SETTLED");
        assertThat(held("captures")).isEqualTo(1);
        assertThat(events()).containsOnlyOnce("PaymentSettled");
    }

    @Test
    void anAnswerThatArrivesTwiceIsAppliedOnce(@Autowired ProviderAnswers answers) {
        authorized();
        commands.handle(Commands.settle(orderId));
        ProviderOperation capture = operations.claimReady(1, Duration.ofSeconds(15)).get(0);
        ProviderAnswer answer = client.send(capture, payment());

        answers.apply(capture, answer);
        answers.apply(capture, answer);

        assertThat(events()).containsOnlyOnce("PaymentSettled");
    }

    // ---- the provider is down ----------------------------------------------------------------------------------

    @Test
    void overHttpAnUnansweredRequestIsAcceptedAndARetryWithTheSameKeyFindsOut() {
        String paymentId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1"));
        String key = key();
        provider.failNext(Fault.UNAVAILABLE);

        ResponseEntity<String> first = api.authorize(paymentId, key);
        runWhatIsPending();
        ResponseEntity<String> retry = api.authorize(paymentId, key);

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<String>read(first.getBody(), "$.status")).isEqualTo("CREATED");
        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(retry.getBody(), "$.status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void waitsLongerAfterEachFailedAttempt() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));
        provider.failNext(Fault.UNAVAILABLE);

        worker.runReady();

        assertThat(worker.runReady()).as("not due yet").isZero();
        assertThat(operation(Kind.AUTHORIZE).attempts()).isEqualTo(1);
        assertThat(status()).as("no answer is not a refusal").isEqualTo("CREATED");
        runWhatIsPending();
        assertThat(status()).isEqualTo("AUTHORIZED");
    }

    // ---- refusals ----------------------------------------------------------------------------------------------

    @Test
    void anAuthorizationTheProviderRefusesDeclinesThePayment() {
        commands.handle(Commands.authorize(orderId, "402", "USD"));

        worker.runReady();

        assertThat(status()).isEqualTo("DECLINED");
        assertThat(events()).containsExactly("PaymentCreated", "PaymentDeclined");
        assertThat(jdbc.queryForObject("SELECT decline_reason FROM payments WHERE order_id = ?", String.class, orderId))
                .isEqualTo("The card was declined");
    }

    /** Authorized before there was a provider, so the provider has nothing to capture. */
    @Test
    void aSettlementTheProviderRefusesIsRejectedEveryTimeItIsAsked() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));
        jdbc.update("UPDATE payments SET status = 'AUTHORIZED' WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM provider_operations WHERE payment_id = ?", payment().getId());

        commands.handle(Commands.settle(orderId));
        worker.runReady();

        assertThat(commands.handle(Commands.settle(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(status()).isEqualTo("AUTHORIZED");
        assertThat(events()).containsExactly("PaymentCreated", "PaymentSettlementRejected", "PaymentSettlementRejected");
    }

    @Test
    void overHttpARefusedSettlementSaysSoEveryTime() {
        String paymentId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1"));
        jdbc.update("UPDATE payments SET status = 'AUTHORIZED' WHERE id = ?::uuid", paymentId);
        String key = key();

        for (ResponseEntity<String> response : List.of(api.settle(paymentId, key), api.settle(paymentId, key))) {
            assertThat(response.getStatusCode().value()).isEqualTo(422);
            assertThat(JsonPath.<String>read(response.getBody(), "$.errorCode")).isEqualTo("PAYMENT_REFUSED");
        }
    }

    // ---- voids that cross something else -----------------------------------------------------------------------

    @Test
    void aVoidBeforeTheAuthorizationWasSentNeverReachesTheProvider() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));

        assertThat(commands.handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.VOIDED);

        assertThat(worker.runReady()).isZero();
        assertThat(status()).isEqualTo("VOIDED");
        assertThat(http.getForEntity(provider.url() + "/v1/payments/" + payment().getId(), String.class).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void aVoidOfAnUnansweredAuthorizationWaitsForItAndThenReleasesTheHold() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));
        provider.failNext(Fault.LOSE_RESPONSE);
        worker.runReady();

        assertThat(commands.handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.REQUESTED);
        assertThat(commands.handle(Commands.voidPayment(orderId))).isEqualTo(Outcome.IN_PROGRESS);
        assertThat(worker.runReady()).as("the void is behind the authorization").isZero();
        runWhatIsPending();

        assertThat(status()).isEqualTo("VOIDED");
        assertThat(held("status")).as("no hold is left on the customer's card").isEqualTo("VOIDED");
        assertThat(events()).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided");
    }

    @Test
    void aVoidWaitingForAnAuthorizationThatIsRefusedIsStillAnswered() {
        commands.handle(Commands.authorize(orderId, "402", "USD"));
        provider.failNext(Fault.UNAVAILABLE);
        worker.runReady();
        commands.handle(Commands.voidPayment(orderId));

        runWhatIsPending();

        assertThat(status()).isEqualTo("DECLINED");
        assertThat(events()).containsExactly("PaymentCreated", "PaymentDeclined", "PaymentVoided");
    }

    @Test
    void aVoidWaitingForASettlementThatWentThroughIsRejected() {
        authorized();
        commands.handle(Commands.settle(orderId));
        provider.failNext(Fault.LOSE_RESPONSE);
        worker.runReady();
        commands.handle(Commands.voidPayment(orderId));

        runWhatIsPending();

        assertThat(status()).isEqualTo("SETTLED");
        assertThat(events()).endsWith("PaymentSettled", "PaymentVoidRejected");
        assertThat(held("voids")).isEqualTo(0);
    }

    @Test
    void aSettlementAskedForDuringAVoidIsRejected() {
        authorized();
        commands.handle(Commands.voidPayment(orderId));

        assertThat(commands.handle(Commands.settle(orderId))).isEqualTo(Outcome.REJECTED);

        runWhatIsPending();
        assertThat(status()).isEqualTo("VOIDED");
    }

    // ---- refunds -----------------------------------------------------------------------------------------------

    @Test
    void aRefundWhoseAnswerWasLostThreeTimesGivesTheMoneyBackOnce() {
        settled();
        commands.handle(Commands.refund(orderId));
        provider.failNext(Fault.LOSE_RESPONSE, Fault.LOSE_RESPONSE, Fault.LOSE_RESPONSE);

        worker.runReady();

        assertThat(held("status")).as("the provider gave the money back").isEqualTo("REFUNDED");
        assertThat(status()).as("and this service does not know").isEqualTo("SETTLED");
        assertThat(commands.handle(Commands.refund(orderId))).as("the sender's retry adds nothing").isEqualTo(Outcome.IN_PROGRESS);

        runWhatIsPending();

        assertThat(operation(Kind.REFUND).attempts()).isEqualTo(4);
        assertThat(status()).isEqualTo("REFUNDED");
        assertThat(held("refunds")).isEqualTo(1);
        assertThat(held("captures")).isEqualTo(1);
        assertThat(events()).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled", "PaymentRefunded");
    }

    @Test
    void aRefundWaitsForAProviderThatIsDown() {
        settled();
        commands.handle(Commands.refund(orderId));
        provider.failNext(Fault.UNAVAILABLE);

        worker.runReady();

        assertThat(status()).as("no answer is not a refusal").isEqualTo("SETTLED");
        assertThat(events()).endsWith("PaymentSettled");
        assertThat(worker.runReady()).as("not due yet").isZero();
        runWhatIsPending();
        assertThat(status()).isEqualTo("REFUNDED");
        assertThat(held("refunds")).isEqualTo(1);
    }

    @Test
    void aProcessThatDiesBeforeOrAfterTheCallRefundsOnce() {
        settled();
        commands.handle(Commands.refund(orderId));
        ProviderOperation taken = operations.claimReady(1, Duration.ofSeconds(15)).get(0); // and the process is gone, before the call

        assertThat(worker.runReady()).as("the operation is still leased to the dead process").isZero();
        jdbc.update("UPDATE provider_operations SET next_attempt_at = now() - interval '1 second' WHERE id = ?", taken.id());
        ProviderOperation again = operations.claimReady(1, Duration.ofSeconds(15)).get(0);
        assertThat(again.id()).as("the same idempotency key").isEqualTo(taken.id());
        client.send(again, payment()); // and this one is gone after the call
        assertThat(status()).isEqualTo("SETTLED");
        runWhatIsPending();

        assertThat(status()).isEqualTo("REFUNDED");
        assertThat(held("refunds")).isEqualTo(1);
        assertThat(events()).containsOnlyOnce("PaymentRefunded");
    }

    /** Settled before there was a provider, so the provider has nothing to give back. */
    @Test
    void aRefundTheProviderRefusesIsRejectedEveryTimeItIsAsked() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));
        jdbc.update("UPDATE payments SET status = 'SETTLED' WHERE order_id = ?", orderId);
        jdbc.update("DELETE FROM provider_operations WHERE payment_id = ?", payment().getId());

        commands.handle(Commands.refund(orderId));
        worker.runReady();

        assertThat(commands.handle(Commands.refund(orderId))).isEqualTo(Outcome.REJECTED);
        assertThat(worker.runReady()).as("the provider is not asked again").isZero();
        assertThat(status()).isEqualTo("SETTLED");
        assertThat(events()).containsExactly("PaymentCreated", "PaymentRefundRejected", "PaymentRefundRejected");
        assertThat(jdbc.queryForList("SELECT payload FROM outbox_events WHERE aggregate_id = ? AND event_type = 'PaymentRefundRejected'",
                String.class, payment().getId())).allSatisfy(event -> {
            assertThat(JsonPath.<String>read(event, "$.status")).isEqualTo("SETTLED");
            assertThat(JsonPath.<String>read(event, "$.reason")).isEqualTo("There is no capture to refund: the payment is NONE");
        });
    }

    @Test
    void aRefundAskedForBeforeTheCaptureIsAnsweredIsRejectedAndTheCaptureGoesOn() {
        authorized();
        commands.handle(Commands.settle(orderId));
        provider.failNext(Fault.LOSE_RESPONSE);
        worker.runReady();

        assertThat(commands.handle(Commands.refund(orderId))).as("whether there is money to give back is not known yet").isEqualTo(Outcome.REJECTED);
        runWhatIsPending();

        assertThat(status()).isEqualTo("SETTLED");
        assertThat(held("refunds")).isEqualTo(0);
        assertThat(events()).endsWith("PaymentAuthorized", "PaymentRefundRejected", "PaymentSettled");

        assertThat(commands.handle(Commands.refund(orderId))).as("now it is").isEqualTo(Outcome.REQUESTED);
        runWhatIsPending();
        assertThat(status()).isEqualTo("REFUNDED");
    }

    /** Whichever gets the payment first, the refund is either made after the capture or not at all. */
    @Test
    void aRefundThatRacesTheCapturesAnswerNeverOvertakesIt() {
        authorized();
        commands.handle(Commands.settle(orderId));

        CompletableFuture<Integer> capture = CompletableFuture.supplyAsync(worker::runReady);
        CompletableFuture<Outcome> refund = CompletableFuture.supplyAsync(() -> commands.handle(Commands.refund(orderId)));
        capture.join();
        boolean asked = refund.join() == Outcome.REQUESTED;
        runWhatIsPending();

        assertThat(status()).isEqualTo(asked ? "REFUNDED" : "SETTLED");
        assertThat(held("status")).isEqualTo(asked ? "REFUNDED" : "CAPTURED");
        assertThat(held("captures")).isEqualTo(1);
        assertThat(held("refunds")).isEqualTo(asked ? 1 : 0);
        assertThat(events()).containsOnlyOnce("PaymentSettled");
    }

    @Test
    void overHttpAnUnansweredRefundIsAcceptedAndARetryWithTheSameKeyFindsOut() {
        String paymentId = settledOverHttp();
        String key = key();
        provider.failNext(Fault.LOSE_RESPONSE);

        ResponseEntity<String> first = api.refund(paymentId, key);
        ResponseEntity<String> another = api.refund(paymentId, key());
        runWhatIsPending();
        ResponseEntity<String> retry = api.refund(paymentId, key);

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<String>read(first.getBody(), "$.status")).isEqualTo("SETTLED");
        assertThat(another.getStatusCode().value()).as("a second refund while the first is on its way").isEqualTo(409);
        assertThat(another.getBody()).contains("already asked for");
        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(retry.getBody(), "$.status")).isEqualTo("REFUNDED");
        assertThat(this.<Integer>heldFor(paymentId, "refunds")).isEqualTo(1);
    }

    @Test
    void overHttpARefusedRefundSaysSoEveryTime() {
        String paymentId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1"));
        jdbc.update("UPDATE payments SET status = 'SETTLED' WHERE id = ?::uuid", paymentId);
        String key = key();

        for (ResponseEntity<String> response : List.of(api.refund(paymentId, key), api.refund(paymentId, key))) {
            assertThat(response.getStatusCode().value()).isEqualTo(422);
            assertThat(JsonPath.<String>read(response.getBody(), "$.errorCode")).isEqualTo("PAYMENT_REFUSED");
        }
        assertThat(jdbc.queryForObject("SELECT status FROM payments WHERE id = ?::uuid", String.class, paymentId)).isEqualTo("SETTLED");
    }

    @Test
    void refundsAskedForAtTheSameTimeWithDifferentKeysGiveTheMoneyBackOnce() {
        String paymentId = settledOverHttp();

        List<Integer> statuses = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> api.refund(paymentId, key()).getStatusCode().value()))
                .toList().stream().map(CompletableFuture::join).toList();

        assertThat(statuses).containsOnlyOnce(200).containsOnly(200, 409);
        assertThat(this.<Integer>heldFor(paymentId, "refunds")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_refund_requests WHERE payment_id = ?::uuid", Integer.class, paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?::uuid AND event_type = 'PaymentRefunded'",
                Integer.class, paymentId)).isEqualTo(1);
    }

    // ---- how the call is made ----------------------------------------------------------------------------------

    @Test
    void callsTheProviderWithoutAnOpenTransaction() {
        AtomicReference<Boolean> inTransaction = new AtomicReference<>();
        doAnswer(call -> {
            inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return call.callRealMethod();
        }).when(client).send(any(), any());

        String paymentId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1"));
        api.authorize(paymentId, key());
        assertThat(inTransaction.getAndSet(null)).as("for an HTTP request").isFalse();

        commands.handle(Commands.authorize(orderId, "10", "USD"));
        worker.runReady();
        assertThat(inTransaction.get()).as("for a command").isFalse();
    }

    @Test
    void workersThatRunAtTheSameTimeSendAnOperationOnce() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));

        List<CompletableFuture<Integer>> runs = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(worker::runReady)).toList();

        assertThat(runs.stream().mapToInt(CompletableFuture::join).sum()).isEqualTo(1);
        assertThat(operation(Kind.AUTHORIZE).attempts()).isEqualTo(1);
    }

    /** An unanswered call lasts until the read timeout, seconds later. Every other payment would wait for it. */
    @Test
    void aCallWithoutAnAnswerDoesNotHoldUpTheOthers() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        UUID slow = UUID.randomUUID();
        commands.handle(Commands.authorize(slow, "11", "USD"));
        UUID slowPayment = payments.findByOrderId(slow).orElseThrow().getId();
        doAnswer(call -> {
            if (call.<Payment>getArgument(1).getId().equals(slowPayment)) {
                answer.await(30, TimeUnit.SECONDS);
            }
            return call.callRealMethod();
        }).when(client).send(any(), any());
        try {
            CompletableFuture<Integer> first = CompletableFuture.supplyAsync(worker::startReady);
            assertThat(first.get(5, TimeUnit.SECONDS)).as("the run is over although the call is not").isEqualTo(1);

            commands.handle(Commands.authorize(orderId, "10", "USD"));
            assertThat(worker.startReady()).isEqualTo(1);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(status()).isEqualTo("AUTHORIZED"));
            assertThat(payments.findByOrderId(slow).orElseThrow().getStatus().name()).isEqualTo("CREATED");
        } finally {
            answer.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(payments.findByOrderId(slow).orElseThrow().getStatus().name()).isEqualTo("AUTHORIZED"));
    }

    @Test
    void oneRunSendsEverythingThatIsReadyButNeverMoreAtOnceThanAllowed() {
        AtomicInteger open = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        doAnswer(call -> {
            most.accumulateAndGet(open.incrementAndGet(), Math::max);
            Thread.sleep(50);
            open.decrementAndGet();
            return call.callRealMethod();
        }).when(client).send(any(), any());
        for (int i = 0; i < 100; i++) {
            commands.handle(Commands.authorize(UUID.randomUUID(), "10", "USD"));
        }

        assertThat(worker.runReady()).isEqualTo(100);

        assertThat(most.get()).isBetween(2, 32);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM provider_operations WHERE status = 'PENDING'", Integer.class)).isZero();
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private void authorized() {
        commands.handle(Commands.authorize(orderId, "10", "USD"));
        worker.runReady();
        assertThat(status()).isEqualTo("AUTHORIZED");
    }

    private String settledOverHttp() {
        String paymentId = PaymentApi.paymentIdOf(api.create(key(), "ORDER-1"));
        api.authorize(paymentId, key());
        assertThat(api.settle(paymentId, key()).getStatusCode().value()).isEqualTo(200);
        return paymentId;
    }

    private void settled() {
        authorized();
        commands.handle(Commands.settle(orderId));
        worker.runReady();
        assertThat(status()).isEqualTo("SETTLED");
    }

    /** Lets the backoffs and the leases run out, until nothing is left. */
    private void runWhatIsPending() {
        do {
            jdbc.update("UPDATE provider_operations SET next_attempt_at = now() - interval '1 second' WHERE status = 'PENDING'");
        } while (worker.runReady() > 0);
    }

    private Payment payment() {
        return payments.findByOrderId(orderId).orElseThrow();
    }

    private ProviderOperation operation(Kind kind) {
        return operations.find(payment().getId(), kind).orElseThrow();
    }

    private String status() {
        return payment().getStatus().name();
    }

    /** What the provider holds for the order's payment. */
    private Object held(String field) {
        return heldFor(payment().getId().toString(), field);
    }

    private <T> T heldFor(String paymentId, String field) {
        return JsonPath.read(http.getForObject(provider.url() + "/v1/payments/" + paymentId, String.class), "$." + field);
    }

    private List<String> events() {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, payment().getId());
    }

    private static String key() {
        return "key-" + UUID.randomUUID();
    }
}
