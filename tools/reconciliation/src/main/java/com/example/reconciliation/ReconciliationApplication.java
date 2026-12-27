package com.example.reconciliation;

public final class ReconciliationApplication {

    private ReconciliationApplication() {
    }

    public static void main(String[] args) {
        System.exit(Reconciliation.run(System.getenv(), System.out, System.err));
    }
}
