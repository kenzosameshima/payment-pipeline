package com.example.messaging;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * The one source of "now" for timestamps this library persists: UTC, truncated to microseconds, which is
 * exactly what PostgreSQL stores and returns for timestamptz. Writing values in that form up front means
 * what was written and what is read back are identical.
 */
public final class MessagingTime {

    private MessagingTime() {
    }

    public static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
