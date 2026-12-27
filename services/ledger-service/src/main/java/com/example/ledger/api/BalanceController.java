package com.example.ledger.api;

import com.example.ledger.ledger.Balance;
import com.example.ledger.ledger.LedgerRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ledger")
public class BalanceController {

    public record AccountView(String currency, String account, String balance) {
    }

    private final LedgerRepository repository;

    public BalanceController(LedgerRepository repository) {
        this.repository = repository;
    }

    /** What the provider owes us per currency, and the number of journal entries: today the settled total and payment count. */
    @GetMapping("/balances")
    public List<Balance> balances() {
        return repository.balances();
    }

    /** What every account holds per currency, added up from all postings. Debits are positive, credits negative. */
    @GetMapping("/accounts")
    public List<AccountView> accounts() {
        return repository.accountBalances().stream()
                .map(account -> new AccountView(account.currency(), account.account(), account.balance().toPlainString()))
                .toList();
    }
}
