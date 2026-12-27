package com.example.reconciliation;

import java.io.PrintStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** One run: reads the sources, compares them, prints what was found, and says how it went with the exit code. */
public final class Reconciliation {

    /** Everything at rest agrees. There may be contradictions in flight, or orders that need a person. */
    public static final int AGREE = 0;
    public static final int DISAGREE = 1;
    /** Nothing was compared, so nothing is known. */
    public static final int COULD_NOT_RUN = 2;

    private Reconciliation() {
    }

    public static int run(Map<String, String> environment, PrintStream out, PrintStream err) {
        try {
            Instant started = Instant.now();
            Settings settings = new Settings(environment);
            Snapshot snapshot;
            try (Sources sources = new Sources(settings)) {
                snapshot = sources.read();
            }
            Report report = Comparison.compare(snapshot, started.minus(settings.gracePeriod));
            print(snapshot, report, out);
            if (out.checkError()) {
                throw new CannotRunException("the report could not be written");
            }
            return report.disagreements().isEmpty() ? AGREE : DISAGREE;
        } catch (CannotRunException ex) {
            err.println("Could not run: " + printable(ex.getMessage()));
        } catch (Throwable ex) {
            // Also errors such as running out of memory: left alone, Java would exit with 1, which means something else here.
            err.println("Could not run: " + printable(ex.toString()));
        }
        return COULD_NOT_RUN;
    }

    private static void print(Snapshot snapshot, Report report, PrintStream out) {
        print("DISAGREEMENT", report.disagreements(), out);
        print("IN_FLIGHT", report.inFlight(), out);
        print("NEEDS_ATTENTION", report.needsAttention(), out);
        out.printf("Compared %d orders, %d payments, %d ledger entries, %d balances and %d payments at the provider: "
                        + "%d disagreements, %d in flight, %d orders need a person.%n",
                snapshot.orders().size(), snapshot.payments().size(), snapshot.entries().size(), snapshot.balances().size(),
                snapshot.providerPayments().size(), report.disagreements().size(), report.inFlight().size(), report.needsAttention().size());
    }

    private static void print(String kind, List<Finding> findings, PrintStream out) {
        for (Finding finding : findings) {
            out.println(printable(kind + " " + finding.code()
                    + (finding.orderId() == null ? "" : " order=" + finding.orderId())
                    + (finding.paymentId() == null ? "" : " payment=" + finding.paymentId())
                    + ": " + finding.sentence()));
        }
    }

    /** Ids and currencies are whatever a source returned: they must not start a line of their own or control the terminal. */
    private static String printable(String text) {
        return String.valueOf(text).replaceAll("\\p{Cntrl}", "?");
    }
}
