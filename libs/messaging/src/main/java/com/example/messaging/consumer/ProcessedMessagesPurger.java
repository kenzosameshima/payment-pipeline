package com.example.messaging.consumer;

import com.example.messaging.MessagingTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Keeps the dedup table from growing forever by deleting records older than the retention. */
public class ProcessedMessagesPurger {

    private static final Logger log = LoggerFactory.getLogger(ProcessedMessagesPurger.class);

    private final ProcessedMessages processedMessages;
    private final MessagingProperties properties;

    public ProcessedMessagesPurger(ProcessedMessages processedMessages, MessagingProperties properties) {
        this.processedMessages = processedMessages;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${messaging.dedup.purge.interval:1h}",
            initialDelayString = "${messaging.dedup.purge.initial-delay:5m}")
    public void purge() {
        try {
            int deleted = processedMessages.purgeBefore(MessagingTime.now().minus(properties.dedup().retention()));
            if (deleted > 0) {
                log.info("Purged {} processed-message records older than {}", deleted, properties.dedup().retention());
            }
        } catch (RuntimeException ex) {
            log.error("Purge of processed messages failed", ex);
        }
    }
}
