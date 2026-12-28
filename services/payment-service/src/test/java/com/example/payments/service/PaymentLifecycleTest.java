package com.example.payments.service;

import com.example.messaging.outbox.OutboxRepository;
import com.example.messaging.outbox.OutboxWriter;
import com.example.observability.ObservabilityAutoConfiguration;
import com.example.payments.config.JacksonConfig;
import com.example.payments.config.PaymentConfig;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.events.PaymentEvents;
import com.example.payments.service.exception.InvalidPaymentStateException;
import com.example.payments.support.PostgresTestConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Every allowed transition of the payment state machine, and every refused one, against a real PostgreSQL. The
 * guard rails matter as much as the transitions: the order saga relies on a settled payment never being voided
 * and a declined one never being authorized.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PostgresTestConfig.class, PaymentLifecycle.class, PaymentMetrics.class, SimpleMeterRegistry.class,
        PaymentEvents.class, OutboxWriter.class, OutboxRepository.class, JacksonConfig.class, PaymentConfig.class})
@ImportAutoConfiguration({JdbcClientAutoConfiguration.class, ObservabilityAutoConfiguration.class})
class PaymentLifecycleTest {

    @Autowired
    private PaymentLifecycle lifecycle;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void createsAPaymentAtTheStoredScaleWithAnUppercaseCurrency() {
        Payment payment = created();

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(payment.getAmount()).isEqualTo(new BigDecimal("125.5000"));
        assertThat(payment.getCurrency()).isEqualTo("USD");
        assertThat(events(payment)).containsExactly("PaymentCreated");
    }

    @Test
    void authorizesACreatedPayment() {
        Payment payment = lifecycle.authorize(created());

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(payment.getAuthorizedAt()).isNotNull();
        assertThat(events(payment)).containsExactly("PaymentCreated", "PaymentAuthorized");
    }

    @Test
    void declinesACreatedPaymentAndKeepsTheReason() {
        Payment payment = lifecycle.decline(created(), "over the limit");

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.DECLINED);
        assertThat(payment.getDeclineReason()).isEqualTo("over the limit");
        assertThat(events(payment)).containsExactly("PaymentCreated", "PaymentDeclined");
    }

    @Test
    void settlesAnAuthorizedPayment() {
        Payment payment = lifecycle.settle(authorized());

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SETTLED);
        assertThat(payment.getSettledAt()).isNotNull();
        assertThat(events(payment)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    @Test
    void voidsAnAuthorizedPaymentAndACreatedOne() {
        Payment fromAuthorized = lifecycle.voidPayment(authorized());
        Payment fromCreated = lifecycle.voidPayment(created());

        assertThat(fromAuthorized.getStatus()).isEqualTo(PaymentStatus.VOIDED);
        assertThat(fromAuthorized.getVoidedAt()).isNotNull();
        assertThat(fromCreated.getStatus()).isEqualTo(PaymentStatus.VOIDED);
        assertThat(events(fromAuthorized)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentVoided");
        assertThat(events(fromCreated)).containsExactly("PaymentCreated", "PaymentVoided");
    }

    @Test
    void refundsASettledPaymentAndNoOther() {
        Payment payment = lifecycle.refund(lifecycle.settle(authorized()));

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(payment.getRefundedAt()).isNotNull();
        assertThat(payment.getSettledAt()).as("it was settled all the same").isNotNull();
        assertThat(events(payment)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled", "PaymentRefunded");

        for (Payment other : List.of(created(), authorized(), lifecycle.decline(created(), "no"), lifecycle.voidPayment(created()), payment)) {
            assertThatThrownBy(() -> lifecycle.refund(other)).isInstanceOf(InvalidPaymentStateException.class)
                    .hasMessage("Only SETTLED payments can be refunded");
        }
    }

    @Test
    void refusesEveryTransitionTheStateMachineDoesNotAllow() {
        Payment settled = lifecycle.settle(authorized());
        Payment declined = lifecycle.decline(created(), "no");
        Payment voided = lifecycle.voidPayment(authorized());
        Payment refunded = lifecycle.refund(lifecycle.settle(authorized()));

        assertThatThrownBy(() -> lifecycle.voidPayment(settled)).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only CREATED or AUTHORIZED payments can be voided");
        assertThatThrownBy(() -> lifecycle.authorize(settled)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.settle(settled)).isInstanceOf(InvalidPaymentStateException.class);

        assertThatThrownBy(() -> lifecycle.authorize(declined)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.settle(declined)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.voidPayment(declined)).isInstanceOf(InvalidPaymentStateException.class);

        assertThatThrownBy(() -> lifecycle.settle(voided)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.authorize(voided)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.voidPayment(voided)).isInstanceOf(InvalidPaymentStateException.class);

        assertThatThrownBy(() -> lifecycle.authorize(refunded)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.settle(refunded)).isInstanceOf(InvalidPaymentStateException.class);
        assertThatThrownBy(() -> lifecycle.voidPayment(refunded)).isInstanceOf(InvalidPaymentStateException.class);
    }

    @Test
    void cannotSettleAPaymentThatWasNeverAuthorizedOrDeclineOneThatWas() {
        assertThatThrownBy(() -> lifecycle.settle(created()))
                .isInstanceOf(InvalidPaymentStateException.class).hasMessage("Only AUTHORIZED payments can be settled");
        assertThatThrownBy(() -> lifecycle.decline(authorized(), "too late"))
                .isInstanceOf(InvalidPaymentStateException.class).hasMessage("Only CREATED payments can be declined");
    }

    @Test
    void aRefusedTransitionLeavesNoEventBehind() {
        Payment settled = lifecycle.settle(authorized());

        assertThatThrownBy(() -> lifecycle.voidPayment(settled)).isInstanceOf(InvalidPaymentStateException.class);

        assertThat(events(settled)).containsExactly("PaymentCreated", "PaymentAuthorized", "PaymentSettled");
    }

    private Payment created() {
        return lifecycle.createForOrder(UUID.randomUUID(), new BigDecimal("125.5"), "usd");
    }

    private Payment authorized() {
        return lifecycle.authorize(created());
    }

    private List<String> events(Payment payment) {
        return jdbc.queryForList("SELECT event_type FROM outbox_events WHERE aggregate_id = ? ORDER BY id", String.class, payment.getId());
    }
}
