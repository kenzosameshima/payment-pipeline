package com.example.system;

import com.example.reconciliation.Reconciliation;
import com.example.system.support.Orders;
import com.example.system.support.Pipeline;
import com.example.system.support.PipelineExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/** Every other test expects the reconciliation to find nothing. This one shows that it would have. */
@ExtendWith(PipelineExtension.class)
class ReconciliationIT {

    @Test
    void findsASettlementTheLedgerHasLost(Pipeline pipeline) {
        Orders orders = new Orders(pipeline, 10);
        String order = orders.place(1, "33.25");
        orders.assertConsistent();

        // Moved to a payment nobody knows, so that it can be put back as it was.
        String payment = orders.paymentId(order);
        String nobody = "00000000-0000-4000-8000-000000000000";
        moveEntry(pipeline, payment, nobody);
        Pipeline.Reconciled reconciled;
        try {
            reconciled = pipeline.reconcile();
        } finally {
            moveEntry(pipeline, nobody, payment);
        }

        assertThat(reconciled.exitCode()).isEqualTo(Reconciliation.DISAGREE);
        assertThat(reconciled.report())
                .contains("DISAGREEMENT SETTLED_NOT_IN_LEDGER order=" + order + " payment=" + payment)
                .contains("DISAGREEMENT LEDGER_ENTRY_NOT_SETTLED payment=" + nobody)
                .contains("2 disagreements");
        orders.assertConsistent();
    }

    /** The ledger's database refuses to change an entry, except to an operator with the rights to switch that off. */
    private static void moveEntry(Pipeline pipeline, String from, String to) {
        JdbcClient ledger = pipeline.ledgerDatabase().sql();
        ledger.sql("ALTER TABLE journal_entries DISABLE TRIGGER journal_entries_immutable").update();
        try {
            int moved = ledger.sql("UPDATE journal_entries SET payment_id = :to::uuid WHERE payment_id = :from::uuid")
                    .param("from", from).param("to", to).update();
            assertThat(moved).isEqualTo(1);
        } finally {
            ledger.sql("ALTER TABLE journal_entries ENABLE TRIGGER journal_entries_immutable").update();
        }
    }
}
