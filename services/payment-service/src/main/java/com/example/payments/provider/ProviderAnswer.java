package com.example.payments.provider;

/**
 * What the provider decided. A refusal is final: asking again would not change it.
 *
 * @param reference the provider's own id for what it did; null for a refusal
 * @param reason    why it refused; null for an approval
 */
public record ProviderAnswer(boolean approved, String reference, String reason) {
}
