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

    private final LedgerRepository repository;

    public BalanceController(LedgerRepository repository) {
        this.repository = repository;
    }

    /** Settled total and payment count per currency. */
    @GetMapping("/balances")
    public List<Balance> balances() {
        return repository.balances();
    }
}
