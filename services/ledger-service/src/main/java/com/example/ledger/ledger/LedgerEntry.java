package com.example.ledger.ledger;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** One settled payment, how much of it was given back, and when this service recorded the later of the two. */
public record LedgerEntry(UUID paymentId, BigDecimal amount, String currency, BigDecimal refundedAmount, OffsetDateTime recordedAt) {
}
