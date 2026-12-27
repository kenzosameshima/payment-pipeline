package com.example.reconciliation;

import com.example.reconciliation.Finding.Code;
import com.example.reconciliation.Snapshot.Balance;
import com.example.reconciliation.Snapshot.LedgerEntry;
import com.example.reconciliation.Snapshot.Money;
import com.example.reconciliation.Snapshot.Order;
import com.example.reconciliation.Snapshot.OrderStatus;
import com.example.reconciliation.Snapshot.Payment;
import com.example.reconciliation.Snapshot.PaymentStatus;
import com.example.reconciliation.Snapshot.ProviderPayment;
import com.example.reconciliation.Snapshot.ProviderStatus;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Each test says what the sources hold; whatever it leaves out is not there. */
class ComparisonTest {

    private static final Instant RESTING_SINCE = Instant.parse("2026-10-04T12:00:00Z");
    private static final Instant LONG_AGO = RESTING_SINCE.minusSeconds(3600);
    private static final Instant JUST_NOW = RESTING_SINCE.plusSeconds(1);

    private final List<Order> orders = new ArrayList<>();
    private final List<Payment> payments = new ArrayList<>();
    private final List<LedgerEntry> entries = new ArrayList<>();
    private final List<Balance> balances = new ArrayList<>();
    private final List<ProviderPayment> provider = new ArrayList<>();

    @Test
    void nothingAtAllAgrees() {
        assertEverythingAgrees();
    }

    @Test
    void aFinishedOrderAgreesWhateverTheScaleOfItsAmounts() {
        order(OrderStatus.CONFIRMED, "P1", "125.5", "USD", LONG_AGO);
        payment("O1", PaymentStatus.SETTLED, "125.5000", "USD", LONG_AGO);
        entry("125.50", "USD", LONG_AGO);
        provider(ProviderStatus.CAPTURED, "125.500", "USD", 1);
        balances.add(new Balance("USD", new BigDecimal("125.5"), 1, new BigDecimal("125.5000"), 1));

        assertEverythingAgrees();
    }

    @Nested
    class OrdersAndPayments {

        @Test
        void aConfirmedOrderNeedsAPayment() {
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_CONFIRMED_NOT_SETTLED);
            Finding finding = compare().disagreements().getFirst();
            assertThat(finding.orderId()).isEqualTo("O1");
            assertThat(finding.paymentId()).isEqualTo("P1");
            assertThat(finding.sentence()).isEqualTo("The order is CONFIRMED, but there is no payment for it.");
        }

        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = "SETTLED", mode = EnumSource.Mode.EXCLUDE)
        void aConfirmedOrderNeedsASettledPayment(PaymentStatus status) {
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);
            payment("O1", status, "10", "USD", LONG_AGO);

            assertThat(codes(compare().disagreements())).contains(Code.ORDER_CONFIRMED_NOT_SETTLED);
        }

        @Test
        void aConfirmedOrderDisagreesWithAPaymentThatWasRefunded() {
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);
            payment("O1", PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.ORDER_CONFIRMED_NOT_SETTLED)
                    .extracting(Finding::sentence).containsExactly("The order is CONFIRMED, but its payment is REFUNDED.");
        }

        @Test
        void aConfirmedOrderNeedsAPaymentOfItsAmount() {
            settledPaymentIn("11", "USD");
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_AMOUNT_MISMATCH);
        }

        @Test
        void aConfirmedOrderNeedsAPaymentInItsCurrency() {
            settledPaymentIn("10", "EUR");
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_AMOUNT_MISMATCH);
        }

        @ParameterizedTest
        @EnumSource(value = OrderStatus.class, names = {"CANCELLED", "REJECTED"})
        void moneyWasTakenForAnOrderThatWasUndone(OrderStatus status) {
            settledPaymentIn("10", "USD");
            order(status, null, "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_UNDONE_BUT_SETTLED);
        }

        @ParameterizedTest
        @EnumSource(value = OrderStatus.class, names = {"CANCELLED", "REJECTED"})
        void moneyIsStillHeldForAnOrderThatWasUndone(OrderStatus status) {
            order(status, null, "10", "USD", LONG_AGO);
            payment("O1", PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.AUTHORIZED, "10", "USD", 0);

            assertDisagreements(Code.ORDER_UNDONE_BUT_HELD);
        }

        @ParameterizedTest
        @EnumSource(value = OrderStatus.class, names = {"AWAITING_PAYMENT", "AWAITING_STOCK", "AWAITING_SETTLEMENT", "CANCELLING"})
        void anOrderNeverHeardThatItsPaymentWasSettled(OrderStatus status) {
            settledPaymentIn("10", "USD");
            order(status, null, "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_UNFINISHED_BUT_SETTLED);
        }

        @ParameterizedTest
        @EnumSource(value = OrderStatus.class, names = {"AWAITING_PAYMENT", "AWAITING_STOCK", "AWAITING_SETTLEMENT", "CANCELLING"})
        void anOrderNeverHeardThatItsPaymentWasRefunded(OrderStatus status) {
            payment("O1", PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            order(status, null, "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.ORDER_UNFINISHED_BUT_SETTLED)
                    .extracting(Finding::sentence).containsExactly("The payment is REFUNDED, but its order is still " + status + ".");
        }

        @ParameterizedTest
        @EnumSource(value = OrderStatus.class, names = {"CANCELLED", "REJECTED"})
        void anUndoneOrderWhoseMoneyWasGivenBackIsAsIntended(OrderStatus status) {
            payment("O1", PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            order(status, "P1", "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).extracting(Finding::code)
                    .doesNotContain(Code.ORDER_UNDONE_BUT_SETTLED, Code.ORDER_UNDONE_BUT_HELD, Code.ORDER_PAYMENT_MISMATCH);
        }

        /** It timed out before it heard of the payment, whose void nevertheless found it. */
        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = {"VOIDED", "DECLINED"})
        void anUndoneOrderNeedNotKnowItsPayment(PaymentStatus status) {
            order(OrderStatus.CANCELLED, null, "10", "USD", LONG_AGO);
            payment("O1", status, "10", "USD", LONG_AGO);

            assertEverythingAgrees();
        }

        @Test
        void anUndoneOrderNeedNotHaveAPayment() {
            order(OrderStatus.CANCELLED, null, "10", "USD", LONG_AGO);

            assertEverythingAgrees();
        }

        @Test
        void anOrderNamesAnotherPaymentThanTheOneMadeForIt() {
            settledPaymentIn("10", "USD");
            order(OrderStatus.CONFIRMED, "P2", "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_PAYMENT_MISMATCH);
        }

        @Test
        void aConfirmedOrderHasToNameItsPayment() {
            settledPaymentIn("10", "USD");
            order(OrderStatus.CONFIRMED, null, "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_PAYMENT_MISMATCH);
        }

        @Test
        void anOrderNamesAPaymentThatDoesNotExist() {
            order(OrderStatus.AWAITING_STOCK, "P1", "10", "USD", LONG_AGO);

            assertDisagreements(Code.ORDER_PAYMENT_MISMATCH);
        }

        @Test
        void aSettledPaymentIsForAnOrderNobodyKnows() {
            settledPaymentIn("10", "USD");

            assertDisagreements(Code.SETTLED_FOR_UNKNOWN_ORDER);
        }

        @Test
        void aRefundedPaymentIsForAnOrderNobodyKnows() {
            payment("O1", PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.SETTLED_FOR_UNKNOWN_ORDER)
                    .extracting(Finding::sentence).containsExactly("The payment is REFUNDED for an order that the order service does not know.");
        }

        @Test
        void aPaymentMadeOverHttpHasNoOrder() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertEverythingAgrees();
        }

        @Test
        void anOrderThatNeedsAttentionIsListedAndNotJudged() {
            settledPaymentIn("99", "EUR");
            order(OrderStatus.NEEDS_ATTENTION, "P2", "10", "USD", JUST_NOW);

            Report report = compare();

            assertThat(report.disagreements()).isEmpty();
            assertThat(report.inFlight()).isEmpty();
            assertThat(codes(report.needsAttention())).containsExactly(Code.ORDER_NEEDS_ATTENTION);
            assertThat(report.needsAttention().getFirst().sentence())
                    .isEqualTo("The saga has given up on the order; its payment is SETTLED.");
        }

        @Test
        void anOrderOrPaymentThatJustChangedIsInFlight() {
            settledPaymentIn("10", "USD");
            order(OrderStatus.CANCELLED, null, "10", "USD", JUST_NOW);
            assertInFlight(Code.ORDER_UNDONE_BUT_SETTLED);

            orders.clear();
            payments.clear();
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", LONG_AGO);
            payment("O1", PaymentStatus.SETTLED, "11", "USD", JUST_NOW);
            entries.clear();
            provider.clear();
            entry("11", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "11", "USD", 1);
            assertInFlight(Code.ORDER_AMOUNT_MISMATCH);
        }

        @Test
        void aPaymentThatWasJustSettledForAnUnknownOrderIsInFlight() {
            payment("O1", PaymentStatus.SETTLED, "10", "USD", JUST_NOW);
            entry("10", "USD", JUST_NOW);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertInFlight(Code.SETTLED_FOR_UNKNOWN_ORDER);
        }

        @Test
        void aRecordThatChangedExactlyAtTheLimitIsAtRest() {
            order(OrderStatus.CONFIRMED, "P1", "10", "USD", RESTING_SINCE);

            assertDisagreements(Code.ORDER_CONFIRMED_NOT_SETTLED);
        }
    }

    @Nested
    class PaymentsAndTheLedger {

        @Test
        void aSettledPaymentHasToBeInTheLedger() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertDisagreements(Code.SETTLED_NOT_IN_LEDGER);
        }

        @Test
        void theEventOfAPaymentThatWasJustSettledIsStillOnItsWay() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", JUST_NOW);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertInFlight(Code.SETTLED_NOT_IN_LEDGER);
        }

        @Test
        void theLedgerHasTheSettledAmount() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);
            entry("10.01", "USD", LONG_AGO);

            assertDisagreements(Code.LEDGER_AMOUNT_MISMATCH);
        }

        @Test
        void theLedgerHasTheSettledCurrency() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);
            entry("10", "EUR", LONG_AGO);

            assertDisagreements(Code.LEDGER_AMOUNT_MISMATCH);
        }

        @Test
        void anEntryNeedsAPayment() {
            entry("10", "USD", LONG_AGO);

            assertDisagreements(Code.LEDGER_ENTRY_NOT_SETTLED);
        }

        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = {"CREATED", "DECLINED", "VOIDED"})
        void anEntryNeedsASettledPayment(PaymentStatus status) {
            payment(null, status, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);

            assertDisagreements(Code.LEDGER_ENTRY_NOT_SETTLED);
        }

        /** The payment may have been read before it was settled, and the ledger afterwards. */
        @Test
        void anEntryThatWasJustRecordedIsInFlight() {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.AUTHORIZED, "10", "USD", 0);
            entry("10", "USD", JUST_NOW);

            assertInFlight(Code.LEDGER_ENTRY_NOT_SETTLED);
        }

        @Test
        void aRefundedPaymentKeepsItsEntry() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            refundedEntry("10.00", "10.000", "USD", LONG_AGO);

            assertThat(compare().disagreements()).extracting(Finding::code).doesNotContain(Code.LEDGER_ENTRY_NOT_SETTLED,
                    Code.SETTLED_NOT_IN_LEDGER, Code.LEDGER_AMOUNT_MISMATCH, Code.REFUND_NOT_IN_LEDGER, Code.LEDGER_REFUND_MISMATCH);
        }

        @Test
        void aRefundedPaymentHasToBeInTheLedger() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.SETTLED_NOT_IN_LEDGER)
                    .extracting(Finding::sentence).containsExactly("The payment is REFUNDED, but the ledger has no entry for it.");
        }

        @Test
        void theLedgerHasTheAmountThatWasRefundedLater() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            refundedEntry("10.01", "10", "USD", LONG_AGO);

            assertThat(compare().disagreements()).extracting(Finding::code).contains(Code.LEDGER_AMOUNT_MISMATCH);
        }

        @Test
        void theLedgerHasTheRefund() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            refundedEntry("10", "0.0000", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.REFUND_NOT_IN_LEDGER)
                    .extracting(Finding::sentence).containsExactly("The payment is REFUNDED, but the ledger has nothing refunded.");
        }

        @Test
        void theEventOfARefundIsStillOnItsWay() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", JUST_NOW);
            refundedEntry("10", "0.0000", "USD", LONG_AGO);

            assertThat(compare().inFlight()).extracting(Finding::code).contains(Code.REFUND_NOT_IN_LEDGER);
            assertThat(compare().disagreements()).extracting(Finding::code).doesNotContain(Code.REFUND_NOT_IN_LEDGER);
        }

        @Test
        void theLedgerHasTheWholeAmountRefunded() {
            payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
            refundedEntry("10", "9.99", "USD", LONG_AGO);

            assertThat(compare().disagreements()).filteredOn(finding -> finding.code() == Code.LEDGER_REFUND_MISMATCH)
                    .extracting(Finding::sentence)
                    .containsExactly("The payment of 10 USD is REFUNDED, but the ledger has 9.99 USD refunded.");
        }

        @Test
        void theLedgerHasNotGivenBackASettledPayment() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);
            refundedEntry("10", "10", "USD", LONG_AGO);

            assertDisagreements(Code.LEDGER_REFUND_NOT_REFUNDED);
            assertThat(compare().disagreements().getFirst().sentence())
                    .isEqualTo("The payment is SETTLED, but the ledger has 10 USD refunded.");
        }

        /** The payment may have been read before it was refunded, and the ledger afterwards. */
        @Test
        void aRefundThatWasJustRecordedIsInFlight() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);
            refundedEntry("10", "10", "USD", JUST_NOW);

            assertInFlight(Code.LEDGER_REFUND_NOT_REFUNDED);
        }

        @Test
        void aBalanceHasTheTotalOfItsEntries() {
            balances.add(new Balance("EUR", new BigDecimal("5"), 1, new BigDecimal("5.0000"), 1));
            balances.add(new Balance("USD", new BigDecimal("11"), 1, new BigDecimal("10"), 1));

            assertDisagreements(Code.LEDGER_BALANCE_MISMATCH);
            assertThat(compare().disagreements().getFirst().sentence())
                    .isEqualTo("The USD balance is 11 from 1 entries, but the ledger has 1 entries that add up to 10.");
        }

        @Test
        void aBalanceHasTheNumberOfItsEntries() {
            balances.add(new Balance("USD", new BigDecimal("10"), 2, new BigDecimal("10"), 1));

            assertDisagreements(Code.LEDGER_BALANCE_MISMATCH);
        }
    }

    @Nested
    class PaymentsAndTheProvider {

        @ParameterizedTest
        @EnumSource(value = ProviderStatus.class, names = {"CAPTURED", "REFUNDED"}, mode = EnumSource.Mode.EXCLUDE)
        void aSettledPaymentHasToBeCaptured(ProviderStatus status) {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);
            provider(status, status == ProviderStatus.NONE ? null : "10", "USD", 0);

            assertDisagreements(Code.SETTLED_NOT_CAPTURED);
        }

        @Test
        void aSettledPaymentIsOneTheProviderKnows() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);

            assertDisagreements(Code.SETTLED_NOT_CAPTURED);
        }

        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = {"SETTLED", "REFUNDED"}, mode = EnumSource.Mode.EXCLUDE)
        void capturedMoneyHasToBeSettledHere(PaymentStatus status) {
            payment(null, status, "10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertDisagreements(Code.CAPTURED_NOT_SETTLED);
        }

        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = {"CREATED", "DECLINED", "VOIDED"})
        void nothingIsHeldForAPaymentThatIsNotAuthorizedHere(PaymentStatus status) {
            payment(null, status, "10", "USD", LONG_AGO);
            provider(ProviderStatus.AUTHORIZED, "10", "USD", 0);

            assertDisagreements(Code.STILL_HELD_AT_PROVIDER);
        }

        @ParameterizedTest
        @EnumSource(value = ProviderStatus.class, names = {"NONE", "VOIDED"})
        void anAuthorizedPaymentIsHeld(ProviderStatus status) {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);
            provider(status, status == ProviderStatus.NONE ? null : "10", "USD", 0);

            assertDisagreements(Code.NOT_HELD_AT_PROVIDER);
        }

        @Test
        void anAuthorizedPaymentIsOneTheProviderKnows() {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);

            assertDisagreements(Code.NOT_HELD_AT_PROVIDER);
        }

        /** Not asked yet, over the limit and so never asked, or voided before anybody asked. */
        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = {"CREATED", "DECLINED", "VOIDED"})
        void theProviderNeedNotHaveHeardOfAPaymentWithoutMoney(PaymentStatus status) {
            payment(null, status, "10", "USD", LONG_AGO);

            assertEverythingAgrees();
        }

        @Test
        void theProviderRefusedAPaymentThatWasDeclined() {
            payment(null, PaymentStatus.DECLINED, "402", "USD", LONG_AGO);
            provider(ProviderStatus.NONE, null, null, 0);

            assertEverythingAgrees();
        }

        @Test
        void theProviderReleasedAPaymentThatWasVoided() {
            payment(null, PaymentStatus.VOIDED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.VOIDED, "10", "USD", 0);

            assertEverythingAgrees();
        }

        @Test
        void moneyIsTakenOnce() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 2);

            assertDisagreements(Code.CAPTURED_MORE_THAN_ONCE);
        }

        @Test
        void aRefundedPaymentAgreesEverywhere() {
            refundedPayment();
            provider(ProviderStatus.REFUNDED, "10.00", "USD", 1, 1);

            assertEverythingAgrees();
        }

        @ParameterizedTest
        @EnumSource(value = ProviderStatus.class, names = "REFUNDED", mode = EnumSource.Mode.EXCLUDE)
        void aRefundedPaymentHasToBeGivenBack(ProviderStatus status) {
            refundedPayment();
            provider(status, status == ProviderStatus.NONE ? null : "10", "USD", 1);

            assertDisagreements(Code.NOT_REFUNDED_AT_PROVIDER);
            assertThat(compare().disagreements().getFirst().sentence())
                    .isEqualTo("The payment is REFUNDED, but the provider has it as " + status + ".");
        }

        @Test
        void aRefundedPaymentIsOneTheProviderKnows() {
            refundedPayment();

            assertDisagreements(Code.NOT_REFUNDED_AT_PROVIDER);
        }

        /** The status alone does not say that money went back. */
        @Test
        void aRefundedPaymentWasRefundedAtLeastOnce() {
            refundedPayment();
            provider(ProviderStatus.REFUNDED, "10", "USD", 1, 0);

            assertDisagreements(Code.NOT_REFUNDED_AT_PROVIDER);
            assertThat(compare().disagreements().getFirst().sentence())
                    .isEqualTo("The payment is REFUNDED, but the provider never refunded it.");
        }

        @ParameterizedTest
        @EnumSource(value = PaymentStatus.class, names = "REFUNDED", mode = EnumSource.Mode.EXCLUDE)
        void moneyGivenBackHasToBeRefundedHere(PaymentStatus status) {
            payment(null, status, "10", "USD", LONG_AGO);
            provider(ProviderStatus.REFUNDED, "10", "USD", 1, 1);

            assertThat(compare().disagreements()).extracting(Finding::code).containsOnlyOnce(Code.REFUNDED_ONLY_AT_PROVIDER)
                    .doesNotContain(Code.SETTLED_NOT_CAPTURED, Code.CAPTURED_NOT_SETTLED, Code.NOT_HELD_AT_PROVIDER, Code.STILL_HELD_AT_PROVIDER);
        }

        /** The provider gave the money back, and the payment service has not applied its answer yet. */
        @Test
        void aRefundThatIsStillBeingAppliedIsInFlight() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", JUST_NOW);
            entry("10", "USD", LONG_AGO);
            provider(ProviderStatus.REFUNDED, "10", "USD", 1, 1);

            assertInFlight(Code.REFUNDED_ONLY_AT_PROVIDER);
        }

        @Test
        void moneyIsGivenBackOnce() {
            refundedPayment();
            provider(ProviderStatus.REFUNDED, "10", "USD", 1, 2);

            assertDisagreements(Code.REFUNDED_MORE_THAN_ONCE);
            assertThat(compare().disagreements().getFirst().sentence()).isEqualTo("The provider refunded the payment 2 times.");
        }

        @Test
        void aSettledPaymentWasCapturedAtLeastOnce() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", LONG_AGO);
            entry("10", "USD", LONG_AGO);
            provider(ProviderStatus.CAPTURED, "10", "USD", 0);

            assertDisagreements(Code.SETTLED_NOT_CAPTURED);
        }

        @Test
        void aRefundedPaymentWasCapturedBefore() {
            refundedPayment();
            provider(ProviderStatus.REFUNDED, "10", "USD", 0, 1);

            assertDisagreements(Code.SETTLED_NOT_CAPTURED);
            assertThat(compare().disagreements().getFirst().sentence())
                    .isEqualTo("The payment is REFUNDED, but the provider never captured it.");
        }

        @Test
        void theProviderHasTheSameAmount() {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.AUTHORIZED, "100", "USD", 0);

            assertDisagreements(Code.PROVIDER_AMOUNT_MISMATCH);
        }

        @Test
        void theProviderHasTheSameCurrency() {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", LONG_AGO);
            provider(ProviderStatus.AUTHORIZED, "10", "EUR", 0);

            assertDisagreements(Code.PROVIDER_AMOUNT_MISMATCH);
        }

        @ParameterizedTest
        @EnumSource(value = ProviderStatus.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
        void theProviderHoldsAPaymentNobodyHereMade(ProviderStatus status) {
            provider(status, "10", "USD", 0);

            assertDisagreements(Code.UNKNOWN_PAYMENT_AT_PROVIDER);
        }

        @Test
        void aRefusalOfAPaymentNobodyHereMadeMovedNothing() {
            provider(ProviderStatus.NONE, null, null, 0);

            assertEverythingAgrees();
        }

        /** The answer may have been lost: the payment service is about to ask again. */
        @Test
        void aPaymentTheProviderWasJustAskedAboutIsInFlight() {
            payment(null, PaymentStatus.AUTHORIZED, "10", "USD", JUST_NOW);
            provider(ProviderStatus.CAPTURED, "10", "USD", 1);

            assertInFlight(Code.CAPTURED_NOT_SETTLED);
        }

        /** The provider was read first, so everything that moved since is in the payment's timestamp. */
        @Test
        void aPaymentThatWasSettledAfterTheProviderWasReadIsInFlight() {
            payment(null, PaymentStatus.SETTLED, "10", "USD", JUST_NOW);
            entry("10", "USD", JUST_NOW);
            provider(ProviderStatus.AUTHORIZED, "10", "USD", 0);

            assertInFlight(Code.SETTLED_NOT_CAPTURED);
        }
    }

    // ---- what the sources hold; always order O1 and payment P1 --------------------------------------------------------

    private void order(OrderStatus status, String paymentId, String amount, String currency, Instant updatedAt) {
        orders.add(new Order("O1", status, paymentId, money(amount, currency), updatedAt));
    }

    private void payment(String orderId, PaymentStatus status, String amount, String currency, Instant updatedAt) {
        payments.add(new Payment("P1", orderId, status, money(amount, currency), updatedAt));
    }

    private void entry(String amount, String currency, Instant recordedAt) {
        refundedEntry(amount, "0.0000", currency, recordedAt);
    }

    private void refundedEntry(String amount, String refunded, String currency, Instant recordedAt) {
        entries.add(new LedgerEntry("P1", money(amount, currency), new BigDecimal(refunded), recordedAt));
    }

    private void provider(ProviderStatus status, String amount, String currency, long captures) {
        provider(status, amount, currency, captures, 0);
    }

    private void provider(ProviderStatus status, String amount, String currency, long captures, long refunds) {
        provider.add(new ProviderPayment("P1", status, amount == null ? null : money(amount, currency), captures, refunds));
    }

    /** A payment without an order that was refunded, on which the payment service and the ledger agree. */
    private void refundedPayment() {
        payment(null, PaymentStatus.REFUNDED, "10", "USD", LONG_AGO);
        refundedEntry("10", "10", "USD", LONG_AGO);
    }

    /** A payment for order O1 on which the payment service, the ledger and the provider agree. */
    private void settledPaymentIn(String amount, String currency) {
        payment("O1", PaymentStatus.SETTLED, amount, currency, LONG_AGO);
        entry(amount, currency, LONG_AGO);
        provider(ProviderStatus.CAPTURED, amount, currency, 1);
    }

    private static Money money(String amount, String currency) {
        return new Money(new BigDecimal(amount), currency);
    }

    // ---- what comes out ----------------------------------------------------------------------------------------------

    private Report compare() {
        return Comparison.compare(new Snapshot(orders, payments, entries, balances, provider), RESTING_SINCE);
    }

    private void assertEverythingAgrees() {
        assertThat(compare()).isEqualTo(new Report(List.of(), List.of(), List.of()));
    }

    private void assertDisagreements(Code... codes) {
        Report report = compare();
        assertThat(codes(report.disagreements())).containsExactly(codes);
        assertThat(report.inFlight()).isEmpty();
        assertThat(report.needsAttention()).isEmpty();
    }

    private void assertInFlight(Code... codes) {
        Report report = compare();
        assertThat(codes(report.inFlight())).containsExactly(codes);
        assertThat(report.disagreements()).isEmpty();
    }

    private static List<Code> codes(List<Finding> findings) {
        return findings.stream().map(Finding::code).toList();
    }
}
