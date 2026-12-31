package com.example.orders.api;

/**
 * What a SKU may look like. It is part of a path here and in the inventory service, and is written to logs and messages, so it
 * has no control characters or slashes and is not a relative path. The inventory service has the same rule.
 */
final class Sku {

    static final int MAX_LENGTH = 64;
    static final String PATTERN = "(?!\\.{1,2}$)[^\\p{Cc}/\\\\]+";
    static final String MESSAGE = "a sku has no control characters or slashes";

    private Sku() {
    }
}
