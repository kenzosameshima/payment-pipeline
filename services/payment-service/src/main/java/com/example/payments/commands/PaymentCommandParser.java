package com.example.payments.commands;

import com.example.payments.domain.CurrencyDecimals;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Turns a Kafka message body into a {@link PaymentCommand}, rejecting anything the service cannot act on.
 *
 * Unlike events, an unknown command type is an error, not something to skip: a sender asking for something
 * this service does not do has a bug, and dropping the request silently would leave its saga waiting. Unknown
 * fields are still ignored, so the sender can add fields without breaking this consumer.
 */
@Component
public class PaymentCommandParser {

    /** payments.amount is NUMERIC(19,4). */
    private static final int MAX_DECIMALS = 4;

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Raw(UUID commandId, String commandType, UUID orderId, BigDecimal amount, String currency) {
    }

    private final ObjectMapper objectMapper;

    public PaymentCommandParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public PaymentCommand parse(String body) {
        if (body == null || body.isBlank()) {
            throw new MalformedCommandException("The message body is empty", null);
        }

        Raw raw;
        try {
            raw = objectMapper.readValue(body, Raw.class);
        } catch (JsonProcessingException ex) {
            throw new MalformedCommandException("The message is not a valid payment command: " + ex.getOriginalMessage(), ex);
        }
        if (raw == null) {
            throw new MalformedCommandException("The message is not a valid payment command: null", null);
        }

        require(raw.commandId() != null, "commandId", raw);
        require(raw.orderId() != null, "orderId", raw);
        CommandType type = CommandType.fromWireName(raw.commandType()).orElseThrow(() ->
                new MalformedCommandException("Unknown command type '" + raw.commandType() + "' (command " + raw.commandId() + ")", null));

        if (type == CommandType.AUTHORIZE_PAYMENT) {
            require(raw.amount() != null && raw.amount().signum() > 0, "amount (a positive number)", raw);
            require(raw.amount().stripTrailingZeros().scale() <= MAX_DECIMALS, "amount (at most 4 decimals)", raw);
            require(raw.currency() != null && raw.currency().matches("[A-Z]{3}"), "currency (3 letters)", raw);
            require(CurrencyDecimals.allow(raw.amount(), raw.currency()), "amount (not possible in " + raw.currency() + ")", raw);
        }
        return new PaymentCommand(raw.commandId(), type, raw.orderId(), raw.amount(), raw.currency());
    }

    private static void require(boolean valid, String field, Raw raw) {
        if (!valid) {
            throw new MalformedCommandException("Missing or invalid " + field + " (command " + raw.commandId() + ")", null);
        }
    }
}
