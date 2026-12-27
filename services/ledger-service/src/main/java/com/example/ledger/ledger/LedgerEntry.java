package com.example.ledger.ledger;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** One settled payment, and when this service recorded it. */
public record LedgerEntry(UUID paymentId, BigDecimal amount, String currency, OffsetDateTime recordedAt) {
}
