package com.example.ledger.support;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class EventsTest {

    @Test
    void neverHandsOutTheSameCurrencyTwice() {
        Set<String> seen = new HashSet<>();

        for (int i = 0; i < 1000; i++) {
            String currency = Events.unusedCurrency();
            assertThat(currency).matches("[A-Z]{3}");
            assertThat(seen.add(currency)).as("%s is new", currency).isTrue();
        }
    }
}
