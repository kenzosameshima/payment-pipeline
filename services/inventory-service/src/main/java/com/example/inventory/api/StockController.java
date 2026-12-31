package com.example.inventory.api;

import com.example.httpsecurity.Caller;
import com.example.inventory.stock.InventoryRepository;
import com.example.inventory.stock.StockChange;
import com.example.inventory.stock.StockLevel;
import com.example.messaging.MessagingTime;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** Stock levels, and the restocking operation. Reservations are made by commands, not over HTTP. */
// No class-level @Validated: Spring MVC validates the constraints on controller parameters itself and answers 400.
// With @Validated the check moves to an AOP proxy that throws ConstraintViolationException, which becomes a 500.
@RestController
@RequestMapping("/api/v1/stock")
public class StockController {

    /**
     * No control characters, line breaks, characters that change the direction of text or slashes, and not a relative path. The
     * order service, which prices SKUs, has the same rule.
     */
    private static final String SKU = "(?!\\.{1,2}$)[^\\p{Cc}\\p{Zl}\\p{Zp}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069/\\\\]+";

    public record SetStockRequest(@NotNull @Min(0) @Max(100_000_000) Integer available) {
    }

    private final InventoryRepository inventory;

    public StockController(InventoryRepository inventory) {
        this.inventory = inventory;
    }

    @GetMapping
    public List<StockLevel> all() {
        return inventory.allStock();
    }

    @GetMapping("/{sku}")
    public StockLevel one(@PathVariable @Size(min = 1, max = 64) @Pattern(regexp = SKU) String sku) {
        return inventory.findStock(sku).orElseThrow(StockController::notFound);
    }

    /** Who set the free quantity, from what to what, oldest first. What orders reserved is not in it. */
    @GetMapping("/{sku}/history")
    public List<StockChange> history(@PathVariable @Size(min = 1, max = 64) @Pattern(regexp = SKU) String sku) {
        if (inventory.findStock(sku).isEmpty()) {
            throw notFound();
        }
        return inventory.changes(sku);
    }

    /** Sets the free quantity of a SKU, creating it if needed, and records who did. Stock reserved for orders is not touched. */
    @PutMapping("/{sku}")
    public StockLevel set(Caller caller, @PathVariable @Size(min = 1, max = 64) @Pattern(regexp = SKU) String sku,
                          @Valid @RequestBody SetStockRequest request) {
        return inventory.setAvailable(sku, request.available(), caller.subject(), MessagingTime.now());
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Stock record not found");
    }
}
