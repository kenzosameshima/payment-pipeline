package com.example.ledger.ledger;

import com.example.ledger.LedgerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Keeps the dedup table from growing forever by deleting records older than the retention. */
@Component
@ConditionalOnProperty(name = "ledger.dedup.purge.enabled", havingValue = "true", matchIfMissing = true)
public class ProcessedEventPurger {

    private static final Logger log = LoggerFactory.getLogger(ProcessedEventPurger.class);

    private final LedgerRepository repository;
    private final LedgerProperties properties;

    public ProcessedEventPurger(LedgerRepository repository, LedgerProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${ledger.dedup.purge.interval:1h}",
            initialDelayString = "${ledger.dedup.purge.initial-delay:5m}")
    public void purge() {
        try {
            int deleted = repository.purgeProcessedBefore(
                    OffsetDateTime.now(ZoneOffset.UTC).minus(properties.dedup().retention()));
            if (deleted > 0) {
                log.info("Purged {} processed-event records older than {}", deleted, properties.dedup().retention());
            }
        } catch (RuntimeException ex) {
            log.error("Purge of processed events failed", ex);
        }
    }
}
