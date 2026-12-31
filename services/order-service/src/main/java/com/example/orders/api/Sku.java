package com.example.orders.api;

/**
 * What a SKU may look like. It is part of a path here and in the inventory service, and is written to logs and messages, so it
 * has no control characters or slashes and is not a relative path. Nor does it have Unicode's own line breaks, or the invisible
 * characters that change the direction of text, which can make one SKU look like another. The inventory service has the same rule.
 */
final class Sku {

    static final int MAX_LENGTH = 64;
    static final String PATTERN = "(?!\\.{1,2}$)[^\\p{Cc}\\p{Zl}\\p{Zp}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069/\\\\]+";
    static final String MESSAGE = "a sku has no control characters, line breaks, text direction characters or slashes";

    private Sku() {
    }
}
