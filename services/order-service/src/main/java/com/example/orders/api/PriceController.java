package com.example.orders.api;

import com.example.httpsecurity.Caller;
import com.example.messaging.MessagingTime;
import com.example.orders.order.CurrencyDecimals;
import com.example.orders.order.InvalidOrderException;
import com.example.orders.order.Price;
import com.example.orders.order.PriceRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/** What things cost. An order is charged at the price when it is placed; a new price does not change orders already placed. */
@RestController
@RequestMapping("/api/v1/prices")
public class PriceController {

    /** The most an amount column holds: 15 integer digits and 4 decimal places. */
    public record SetPriceRequest(
            @NotNull @Positive(message = "unitPrice must be greater than zero")
            @Digits(integer = 15, fraction = 4, message = "unitPrice must have at most 15 integer digits and 4 decimal places") BigDecimal unitPrice) {
    }

    private final PriceRepository prices;

    public PriceController(PriceRepository prices) {
        this.prices = prices;
    }

    /** The price in every currency the SKU is sold in; none if it is not sold. */
    @GetMapping("/{sku}")
    public List<Price> get(@PathVariable @Size(min = 1, max = Sku.MAX_LENGTH) @Pattern(regexp = Sku.PATTERN, message = Sku.MESSAGE) String sku) {
        return prices.current(sku);
    }

    @PutMapping("/{sku}/{currency}")
    public Price set(Caller caller, @PathVariable @Size(min = 1, max = Sku.MAX_LENGTH) @Pattern(regexp = Sku.PATTERN, message = Sku.MESSAGE) String sku,
                     @PathVariable @Pattern(regexp = "[A-Z]{3}", message = "currency must be a 3-letter ISO code") String currency,
                     @Valid @RequestBody SetPriceRequest request) {
        if (!CurrencyDecimals.allow(request.unitPrice(), currency)) {
            throw InvalidOrderException.impossibleAmount(request.unitPrice(), currency);
        }
        Price price = new Price(sku, currency, request.unitPrice(), MessagingTime.now());
        prices.add(price, caller.subject());
        return price;
    }
}
