package com.example.payments.commands;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A request to the payment service, as sent by the order service (schema version 1).
 *
 * @param commandId identity of this command; applying it twice is harmless because the id is recorded
 * @param type      what to do
 * @param orderId   the order the payment is for. The payment's merchant reference is this id, so every
 *                  command about one order finds the same payment, and it is the Kafka key, so the
 *                  commands of one order are applied in the order they were sent.
 * @param amount    for AuthorizePayment only
 * @param currency  for AuthorizePayment only
 */
public record PaymentCommand(UUID commandId, CommandType type, UUID orderId, BigDecimal amount, String currency) {
}
