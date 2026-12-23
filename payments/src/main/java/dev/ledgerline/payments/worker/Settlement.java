package dev.ledgerline.payments.worker;

import dev.ledgerline.payments.domain.Payment;
import dev.ledgerline.payments.domain.PaymentState;
import dev.ledgerline.payments.domain.Posting;
import dev.ledgerline.payments.store.LedgerStore;
import dev.ledgerline.payments.store.PaymentStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The only code that finishes a payment: state, ledger and reservation change together. */
@Component
public class Settlement {
    private final PaymentStore payments;
    private final LedgerStore ledger;
    private final MeterRegistry metrics;

    Settlement(PaymentStore payments, LedgerStore ledger, MeterRegistry metrics) {
        this.payments = payments;
        this.ledger = ledger;
        this.metrics = metrics;
    }

    /** @return false if someone else changed the payment first, in which case nothing was written */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean finish(Payment seen, PaymentState outcome, String reason, String actor) {
        if (!outcome.isFinal()) throw new IllegalArgumentException(outcome + " is not a final state");
        Optional<Payment> done = payments.transition(seen, outcome, null, reason, actor);
        if (done.isEmpty()) return false;
        if (outcome == PaymentState.SUCCEEDED) {
            ledger.post("PAYMENT", seen.id(), "Payment settled", Posting.transfer(seen.sourceAccountId(),
                    seen.destinationAccountId(), seen.amountMinor(), seen.currency()));
            payments.closeReservation(seen.id(), "CONSUMED");
        } else {
            payments.closeReservation(seen.id(), "RELEASED");
        }
        afterCommit(() -> Timer.builder("ledgerline.payment.completion").tag("outcome", outcome.name())
                .publishPercentileHistogram().maximumExpectedValue(Duration.ofMinutes(10)).register(metrics)
                .record(Duration.between(done.get().createdAt(), done.get().updatedAt())));
        return true;
    }

    /** Metrics must not count work that was rolled back. */
    static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
