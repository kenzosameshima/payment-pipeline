package com.example.payments.outbox;

import com.example.payments.service.Timestamps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Deletes published events once they are older than the retention period, so the table stays small. */
@Component
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPurger {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurger.class);

    private final OutboxEventRepository repository;
    private final OutboxProperties properties;
    private final TransactionTemplate transactions;

    public OutboxPurger(OutboxEventRepository repository,
                        OutboxProperties properties,
                        TransactionTemplate transactions) {
        this.repository = repository;
        this.properties = properties;
        this.transactions = transactions;
    }

    @Scheduled(fixedDelayString = "${outbox.purge.interval:10m}", initialDelayString = "${outbox.purge.initial-delay:1m}")
    public void purge() {
        try {
            Integer deleted = transactions.execute(status ->
                    repository.deletePublishedBefore(Timestamps.now().minus(properties.retention())));
            if (deleted != null && deleted > 0) {
                log.info("Purged {} published outbox events older than {}", deleted, properties.retention());
            }
        } catch (RuntimeException ex) {
            log.error("Outbox purge failed", ex);
        }
    }
}
