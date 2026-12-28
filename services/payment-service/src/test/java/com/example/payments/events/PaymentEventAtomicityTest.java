package com.example.payments.events;

import com.example.messaging.outbox.OutboxWriter;
import com.example.payments.commands.PaymentCommand;
import com.example.payments.commands.PaymentCommandHandler;
import com.example.payments.commands.PaymentCommandHandler.Outcome;
import com.example.payments.support.Commands;
import com.example.payments.support.PostgresTestConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * The point of the outbox: the state change and its event commit together or not at all.
 * Here the event cannot be written, and the payment must not exist either.
 */
@SpringBootTest(properties = {"outbox.relay.enabled=false", "spring.kafka.listener.auto-startup=false"})
@Import(PostgresTestConfig.class)
class PaymentEventAtomicityTest {

    @Autowired
    private PaymentCommandHandler commands;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoSpyBean
    private OutboxWriter outbox;

    @Test
    void aPaymentIsNotCreatedWhenItsEventCannotBeWritten() {
        UUID orderId = UUID.randomUUID();
        PaymentCommand authorize = Commands.authorize(orderId, "125.5", "USD");
        // Stub the spy behind the transactional proxy; calling through the proxy here, outside a
        // transaction, would trip the MANDATORY check in the test thread instead.
        OutboxWriter spy = AopTestUtils.getUltimateTargetObject(outbox);
        doThrow(new IllegalStateException("outbox unavailable")).doCallRealMethod().when(spy).record(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> commands.handle(authorize)).hasMessage("outbox unavailable");

        assertThat(paymentsOf(orderId)).as("no payment without its event").isZero();
        assertThat(commands.handle(authorize)).as("the command can be delivered again").isEqualTo(Outcome.REQUESTED);
        assertThat(paymentsOf(orderId)).isEqualTo(1);
    }

    private long paymentsOf(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE order_id = ?", Long.class, orderId);
    }
}
