package dev.ledgerline.payments.worker;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.crash.CrashPoints;
import dev.ledgerline.payments.domain.Payment;
import dev.ledgerline.payments.domain.PaymentState;
import dev.ledgerline.payments.store.PaymentStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Takes one payment one step further. Safe to call any number of times, for any payment, from any number of workers.
 *
 * <p>Three separate steps: claim (transaction), ask the bank (no transaction), record the answer (transaction).
 * What to do is decided by the payment's saved state, never by the message, so duplicates and restarts need no
 * special handling.
 */
@Component
public class PaymentProcessor {
    private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);
    private static final String ACTOR = "worker";

    /** @param mayHaveReachedBank true unless this is certainly the first attempt */
    private record Claim(Payment payment, boolean mayHaveReachedBank) {
    }

    private final PaymentStore payments;
    private final Settlement settlement;
    private final BankClient bank;
    private final TransactionTemplate tx;
    private final CrashPoints crash;
    private final MeterRegistry metrics;
    private final LedgerlineProperties properties;
    private final Backoff backoff;

    PaymentProcessor(PaymentStore payments, Settlement settlement, BankClient bank, TransactionTemplate tx,
                     CrashPoints crash, MeterRegistry metrics, LedgerlineProperties properties) {
        this.payments = payments;
        this.settlement = settlement;
        this.bank = bank;
        this.tx = tx;
        this.crash = crash;
        this.metrics = metrics;
        this.properties = properties;
        this.backoff = new Backoff(properties.worker().retryBase(), properties.worker().retryMax());
    }

    public void process(UUID paymentId) {
        Claim claim = tx.execute(status -> {
            Claim c = claim(paymentId);
            crash.reached(CrashPoints.WORKER_BEFORE_CLAIM_COMMIT);
            return c;
        });
        if (claim == null) return;
        crash.reached(CrashPoints.WORKER_AFTER_CLAIM_COMMIT);

        BankAnswer answer = askBank(claim);
        crash.reached(CrashPoints.WORKER_AFTER_BANK_CALL);

        tx.executeWithoutResult(status -> {
            record(claim.payment(), answer);
            crash.reached(CrashPoints.WORKER_BEFORE_RESULT_COMMIT);
        });
        crash.reached(CrashPoints.WORKER_AFTER_RESULT_COMMIT);
    }

    /** @return null if there is nothing left for a worker to do */
    private Claim claim(UUID id) {
        // The outbox row commits together with the payment, so an unknown id is never just "too early".
        Payment p = payments.findForUpdate(id)
                .orElseThrow(() -> new PoisonMessageException("Message names a payment that does not exist"));
        return switch (p.state()) {
            case PENDING -> new Claim(payments.transition(p, PaymentState.PROCESSING, properties.sweepAfter(),
                    "Claimed by a worker", ACTOR).orElseThrow(), false);
            case PROCESSING, UNKNOWN -> {
                metrics.counter("ledgerline.payment.retries").increment();
                yield new Claim(payments.startAnotherAttempt(p, properties.sweepAfter()), true);
            }
            case SUCCEEDED, FAILED, NEEDS_REVIEW -> {
                log.info("Nothing to do, payment is already {}", p.state());
                yield null;
            }
        };
    }

    private BankAnswer askBank(Claim claim) {
        Payment p = claim.payment();
        if (!claim.mayHaveReachedBank()) return bank.submit(p);
        BankAnswer known = bank.lookup(p);
        if (known instanceof BankAnswer.NotFound && !outOfAttempts(p)) {
            // Perhaps never sent, perhaps still in flight. Sending again under the same key is right either way.
            return bank.submit(p);
        }
        return known;
    }

    private void record(Payment p, BankAnswer answer) {
        boolean written = switch (answer) {
            case BankAnswer.Approved a -> settlement.finish(p, PaymentState.SUCCEEDED, "Bank approved, reference " + a.reference() + onAttempt(p), ACTOR);
            case BankAnswer.Declined d -> settlement.finish(p, PaymentState.FAILED, d.reason() + onAttempt(p), ACTOR);
            case BankAnswer.Contradiction c -> review(p, c.reason());
            case BankAnswer.NotFound n -> unresolved(p, "Bank has no record of the transfer");
            case BankAnswer.NoAnswer n -> unresolved(p, "No clear answer from the bank: " + n.reason());
        };
        if (written) log.info("Bank answered {}", answer);
        else log.info("Another worker has already moved this payment on, so this answer is dropped: {}", answer);
    }

    private boolean unresolved(Payment p, String reason) {
        if (outOfAttempts(p)) return review(p, reason + ", after " + p.attemptCount() + " attempts");
        var delay = backoff.delay(p.attemptCount());
        return p.state() == PaymentState.UNKNOWN
                ? payments.retryLater(p, delay)
                : payments.transition(p, PaymentState.UNKNOWN, delay, reason, ACTOR).isPresent();
    }

    /** The state machine only allows UNKNOWN to NEEDS_REVIEW, so a PROCESSING payment passes through UNKNOWN. */
    private boolean review(Payment p, String reason) {
        if (p.state() == PaymentState.PROCESSING) {
            var unknown = payments.transition(p, PaymentState.UNKNOWN, properties.sweepAfter(), reason, ACTOR);
            return unknown.isPresent() && review(unknown.get(), reason);
        }
        return payments.transition(p, PaymentState.NEEDS_REVIEW, null, reason, ACTOR).isPresent();
    }

    private static String onAttempt(Payment p) {
        return p.attemptCount() > 1 ? ", learned on attempt " + p.attemptCount() : "";
    }

    private boolean outOfAttempts(Payment p) {
        return p.attemptCount() >= properties.worker().maxAttempts();
    }
}
