package com.example.ledger;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param dedup how long the record of applied events is kept
 */
@ConfigurationProperties(prefix = "ledger")
public record LedgerProperties(@DefaultValue Dedup dedup) {

    /**
     * @param retention keep this longer than the topic's own retention (7 days by default in Kafka).
     *                  Even after it passes, redelivering an old settlement cannot double count: the
     *                  ledger entry's unique payment id still rejects it.
     */
    public record Dedup(@DefaultValue("7d") Duration retention) {
    }
}
