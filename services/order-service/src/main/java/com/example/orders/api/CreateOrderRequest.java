package com.example.orders.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * An order: what is wanted, and the amount to charge for it. The amount accepts at most 15 integer digits and 4
 * decimal places, which is what the payment service stores, so nothing is rounded silently on the way.
 */
public record CreateOrderRequest(
        @NotEmpty @Size(max = 100, message = "an order has at most 100 items") List<@NotNull @Valid ItemRequest> items,
        @NotNull @DecimalMin(value = "0.01", message = "amount must be greater than zero")
        @Digits(integer = 15, fraction = 4, message = "amount must have at most 15 integer digits and 4 decimal places") BigDecimal amount,
        @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "currency must be a 3-letter ISO code") String currency) {

    public record ItemRequest(
            @NotBlank @Size(max = 64, message = "a sku has at most 64 characters") String sku,
            @NotNull @Min(1) @Max(value = 1_000_000, message = "quantity must be at most 1000000") Integer quantity) {
    }
}
