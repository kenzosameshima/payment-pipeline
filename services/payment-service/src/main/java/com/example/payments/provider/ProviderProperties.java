package com.example.payments.provider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param baseUrl        where the payment provider is
 * @param connectTimeout how long to wait for a connection
 * @param readTimeout    how long to wait for an answer
 * @param lease          how long an operation belongs to the worker that took it. A worker that dies gives it up when
 *                       this ends, so it must be longer than a call can take
 * @param maxBackoff     the longest wait between two attempts
 * @param httpWait       how long an HTTP request waits for an answer another request or the worker is getting
 * @param maxConcurrentCalls how many calls one instance's worker makes at the same time. Together with how long the
 *                       provider takes, it limits how many operations a second an instance can carry out
 */
@ConfigurationProperties(prefix = "payments.provider")
public record ProviderProperties(
        String baseUrl,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("4s") Duration readTimeout,
        @DefaultValue("15s") Duration lease,
        @DefaultValue("30s") Duration maxBackoff,
        @DefaultValue("6s") Duration httpWait,
        @DefaultValue("32") int maxConcurrentCalls) {

    public ProviderProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("payments.provider.base-url is required");
        }
        if (maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("payments.provider.max-concurrent-calls must be at least 1");
        }
        if (lease.compareTo(connectTimeout.plus(readTimeout)) <= 0) {
            throw new IllegalArgumentException("payments.provider.lease must be longer than connect-timeout and read-timeout together");
        }
    }
}
