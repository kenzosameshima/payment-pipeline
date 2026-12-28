package com.example.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;

/**
 * @param authorizationLimit the largest amount that can be authorized, by command or over HTTP; a larger one is
 *                           declined. It stands in for a real risk decision and gives the order saga a failure
 *                           to compensate for, without a second system.
 */
@ConfigurationProperties(prefix = "payments")
public record PaymentProperties(@DefaultValue("10000.00") BigDecimal authorizationLimit) {
}
