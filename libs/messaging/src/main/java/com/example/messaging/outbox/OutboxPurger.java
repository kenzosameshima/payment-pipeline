package com.example.messaging.outbox;

import com.example.messaging.MessagingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Deletes published events once they are older than the retention period, so the table stays small. */
public class OutboxPurger {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurger.class);

    private final OutboxRepository repository;
    private final OutboxProperties properties;

    public OutboxPurger(OutboxRepository repository, OutboxProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${outbox.purge.interval:10m}", initialDelayString = "${outbox.purge.initial-delay:1m}")
    public void purge() {
        try {
            int deleted = repository.deletePublishedBefore(MessagingTime.now().minus(properties.retention()));
            if (deleted > 0) {
                log.info("Purged {} published outbox events older than {}", deleted, properties.retention());
            }
        } catch (RuntimeException ex) {
            log.error("Outbox purge failed", ex);
        }
    }
}
