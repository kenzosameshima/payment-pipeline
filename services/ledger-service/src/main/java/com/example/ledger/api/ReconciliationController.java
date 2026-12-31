package com.example.ledger.api;

import com.example.ledger.ledger.BalanceCheck;
import com.example.ledger.ledger.LedgerEntry;
import com.example.ledger.ledger.LedgerRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** What the reconciliation tool reads. Amounts are strings, so no reader can turn them into floating point. */
@RestController
@RequestMapping("/api/v1/ledger")
public class ReconciliationController {

    private static final int MAX_PAGE = 500;

    public record EntryView(UUID paymentId, String amount, String currency, String refundedAmount, OffsetDateTime recordedAt) {
    }

    public record BalanceCheckView(String currency, String total, long entries, String entriesTotal, long entriesCount) {
    }

    private final LedgerRepository repository;

    public ReconciliationController(LedgerRepository repository) {
        this.repository = repository;
    }

    /** The entries after this payment, ordered by payment id. An empty page is the end. */
    @GetMapping("/entries")
    public List<EntryView> entries(@RequestParam(required = false) UUID after, @RequestParam(defaultValue = "" + MAX_PAGE) int limit) {
        if (limit < 1 || limit > MAX_PAGE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit must be from 1 to " + MAX_PAGE);
        }
        return repository.entriesAfter(after, limit).stream().map(ReconciliationController::view).toList();
    }

    /** Each balance next to what its entries add up to, as they were at one moment. */
    @GetMapping("/balances/check")
    public List<BalanceCheckView> checkBalances() {
        return repository.checkBalances().stream().map(ReconciliationController::view).toList();
    }

    private static EntryView view(LedgerEntry entry) {
        return new EntryView(entry.paymentId(), entry.amount().toPlainString(), entry.currency(),
                entry.refundedAmount().toPlainString(), entry.recordedAt());
    }

    private static BalanceCheckView view(BalanceCheck check) {
        return new BalanceCheckView(check.currency(), check.total().toPlainString(), check.entries(),
                check.entriesTotal().toPlainString(), check.entriesCount());
    }
}
