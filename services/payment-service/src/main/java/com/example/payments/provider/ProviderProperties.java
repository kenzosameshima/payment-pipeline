package com.example.payments.provider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param baseUrl              where the payment provider is
 * @param apiKey               says to the provider who is asking; required unless {@code allowUnauthenticated} is true
 * @param allowUnauthenticated allows starting without an API key (for tests against an unauthenticated simulator only)
 * @param connectTimeout       how long to wait for a connection
 * @param readTimeout          how long to wait for an answer
 * @param lease                how long an operation belongs to the worker that took it. A worker that dies gives it up when
 *                             this ends, so it must be longer than a call can take
 * @param maxBackoff           the longest wait between two attempts
 * @param httpWait             how long an HTTP request waits for an answer another request or the worker is getting
 * @param maxConcurrentCalls   how many calls one instance's worker makes at the same time. Together with how long the
 *                             provider takes, it limits how many operations a second an instance can carry out
 */
@ConfigurationProperties(prefix = "payments.provider")
public record ProviderProperties(
        String baseUrl,
        @DefaultValue("") String apiKey,
        @DefaultValue("false") boolean allowUnauthenticated,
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
        if (apiKey.isBlank() && !allowUnauthenticated) {
            throw new IllegalArgumentException(
                    "payments.provider.api-key is required unless payments.provider.allow-unauthenticated is true");
        }
        // Checked here because the HTTP client, given a header it cannot send, quotes it in its exception.
        if (!apiKey.isBlank() && !apiKey.matches("[A-Za-z0-9._~+/=-]+")) {
            throw new IllegalArgumentException("payments.provider.api-key has characters that a key cannot have");
        }
        if (maxConcurrentCalls < 1) {
            throw new IllegalArgumentException("payments.provider.max-concurrent-calls must be at least 1");
        }
        if (lease.compareTo(connectTimeout.plus(readTimeout)) <= 0) {
            throw new IllegalArgumentException("payments.provider.lease must be longer than connect-timeout and read-timeout together");
        }
    }

    /** Without the key, which would otherwise end up in a log. */
    @Override
    public String toString() {
        return "ProviderProperties[baseUrl=" + baseUrl + ", allowUnauthenticated=" + allowUnauthenticated
                + ", connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout
                + ", lease=" + lease + ", maxBackoff=" + maxBackoff + ", httpWait=" + httpWait
                + ", maxConcurrentCalls=" + maxConcurrentCalls + "]";
    }
}
