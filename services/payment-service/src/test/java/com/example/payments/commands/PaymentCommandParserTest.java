package com.example.payments.commands;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentCommandParserTest {

    private final PaymentCommandParser parser = new PaymentCommandParser(new ObjectMapper());

    private final UUID commandId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();

    @Test
    void parsesAnAuthorization() {
        PaymentCommand command = parser.parse(authorize("125.5000", "USD"));

        assertThat(command.commandId()).isEqualTo(commandId);
        assertThat(command.type()).isEqualTo(CommandType.AUTHORIZE_PAYMENT);
        assertThat(command.orderId()).isEqualTo(orderId);
        assertThat(command.amount()).isEqualByComparingTo(new BigDecimal("125.5"));
        assertThat(command.currency()).isEqualTo("USD");
    }

    @Test
    void parsesSettleVoidAndRefundWithoutAnAmount() {
        assertThat(parser.parse(simple("SettlePayment")).type()).isEqualTo(CommandType.SETTLE_PAYMENT);
        assertThat(parser.parse(simple("VoidPayment")).type()).isEqualTo(CommandType.VOID_PAYMENT);
        assertThat(parser.parse(simple("RefundPayment")).type()).isEqualTo(CommandType.REFUND_PAYMENT);
    }

    @Test
    void ignoresFieldsAddedByALaterVersionOfTheSender() {
        String body = simple("SettlePayment").replace("}", ",\"priority\":\"high\"}");

        assertThat(parser.parse(body).orderId()).isEqualTo(orderId);
    }

    @Test
    void rejectsAnUnknownCommandTypeBecauseDroppingItWouldLeaveTheSenderWaiting() {
        assertThatThrownBy(() -> parser.parse(simple("FreezePayment")))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("Unknown command type 'FreezePayment'");
    }

    @Test
    void rejectsAMessageThatIsNotJson() {
        assertThatThrownBy(() -> parser.parse("this is not json"))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("not a valid payment command");
    }

    @Test
    void rejectsAnEmptyBody() {
        assertThatThrownBy(() -> parser.parse(" ")).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(null)).isInstanceOf(MalformedCommandException.class);
    }

    @Test
    void rejectsACommandWithoutAnIdOrAnOrder() {
        assertThatThrownBy(() -> parser.parse("{\"commandType\":\"SettlePayment\",\"orderId\":\"" + orderId + "\"}"))
                .isInstanceOf(MalformedCommandException.class).hasMessageContaining("commandId");
        assertThatThrownBy(() -> parser.parse("{\"commandId\":\"" + commandId + "\",\"commandType\":\"SettlePayment\"}"))
                .isInstanceOf(MalformedCommandException.class).hasMessageContaining("orderId");
    }

    @Test
    void rejectsAnAuthorizationWithoutAPositiveAmount() {
        assertThatThrownBy(() -> parser.parse(simple("AuthorizePayment"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(authorize("0", "USD"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(authorize("-5", "USD"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(authorize("twelve", "USD"))).isInstanceOf(MalformedCommandException.class);
    }

    @Test
    void rejectsAnAmountTheColumnWouldRound() {
        assertThatThrownBy(() -> parser.parse(authorize("10.12345", "USD")))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("4 decimals");
    }

    @Test
    void rejectsAnAmountTheCurrencyCannotExpress() {
        assertThatThrownBy(() -> parser.parse(authorize("10.123", "USD"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(authorize("10.5", "JPY"))).isInstanceOf(MalformedCommandException.class);
        assertThatThrownBy(() -> parser.parse(authorize("10", "ZZZ"))).isInstanceOf(MalformedCommandException.class);
        assertThat(parser.parse(authorize("10.123", "KWD")).amount()).isEqualByComparingTo("10.123");
    }

    @Test
    void acceptsTrailingZerosBeyondTheFourthDecimal() {
        assertThat(parser.parse(authorize("10.50000000", "USD")).amount()).isEqualByComparingTo("10.5");
    }

    @Test
    void rejectsACurrencyThatIsNotThreeLetters() {
        assertThatThrownBy(() -> parser.parse(authorize("10", "usd")))
                .isInstanceOf(MalformedCommandException.class)
                .hasMessageContaining("currency");
    }

    private String authorize(String amount, String currency) {
        return "{\"commandId\":\"" + commandId + "\",\"commandType\":\"AuthorizePayment\",\"orderId\":\"" + orderId
                + "\",\"amount\":\"" + amount + "\",\"currency\":\"" + currency + "\"}";
    }

    private String simple(String type) {
        return "{\"commandId\":\"" + commandId + "\",\"commandType\":\"" + type + "\",\"orderId\":\"" + orderId + "\"}";
    }
}
