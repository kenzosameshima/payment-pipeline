package com.example.payments.api;

import com.example.payments.repository.PaymentExport;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** What the reconciliation tool reads: every payment, whoever it belongs to. */
@RestController
public class PaymentExportController {

    /** The amount is a string, so no reader can turn it into floating point. */
    public record ExportedPayment(UUID id, UUID orderId, String status, String amount, String currency, OffsetDateTime updatedAt) {
    }

    private final PaymentExport export;

    public PaymentExportController(PaymentExport export) {
        this.export = export;
    }

    /** The payments after this one, ordered by id. An empty page is the end. */
    @GetMapping("/api/v1/payments/export")
    public List<ExportedPayment> export(@RequestParam(required = false) UUID after,
                                        @RequestParam(defaultValue = "500") @Min(1) @Max(500) int limit) {
        return export.after(after, limit).stream()
                .map(row -> new ExportedPayment(row.id(), row.orderId(), row.status(), row.amount().toPlainString(), row.currency(), row.updatedAt()))
                .toList();
    }
}
