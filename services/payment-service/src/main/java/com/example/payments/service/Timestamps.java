package com.example.payments.service;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Single source of "now" for persisted timestamps.
 *
 * PostgreSQL stores timestamptz with microsecond precision and returns it in UTC. Producing values
 * in exactly that form up front keeps the response to the original request identical to every
 * idempotent replay, which is read back from the database.
 */
public final class Timestamps {

    private Timestamps() {
    }

    public static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
