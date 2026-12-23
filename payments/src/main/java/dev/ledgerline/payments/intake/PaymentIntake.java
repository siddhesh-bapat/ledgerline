package dev.ledgerline.payments.intake;

import dev.ledgerline.payments.api.ApiException;
import dev.ledgerline.payments.api.Views.AccountView;
import dev.ledgerline.payments.api.Views.FundRequest;
import dev.ledgerline.payments.api.Views.PaymentRequest;
import dev.ledgerline.payments.api.Views.PaymentView;
import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.crash.CrashPoints;
import dev.ledgerline.payments.domain.Account;
import dev.ledgerline.payments.domain.Posting;
import dev.ledgerline.payments.store.AccountStore;
import dev.ledgerline.payments.store.LedgerStore;
import dev.ledgerline.payments.store.OutboxStore;
import dev.ledgerline.payments.store.PaymentStore;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Accepts money movements. Everything one request writes is committed together or not at all. */
@Service
public class PaymentIntake {
    private static final Logger log = LoggerFactory.getLogger(PaymentIntake.class);

    private final TransactionTemplate tx;
    private final IdempotentRequests idempotent;
    private final AccountStore accounts;
    private final PaymentStore payments;
    private final LedgerStore ledger;
    private final OutboxStore outbox;
    private final CrashPoints crash;
    private final LedgerlineProperties properties;

    PaymentIntake(TransactionTemplate tx, IdempotentRequests idempotent, AccountStore accounts, PaymentStore payments,
                  LedgerStore ledger, OutboxStore outbox, CrashPoints crash, LedgerlineProperties properties) {
        this.tx = tx;
        this.idempotent = idempotent;
        this.accounts = accounts;
        this.payments = payments;
        this.ledger = ledger;
        this.outbox = outbox;
        this.crash = crash;
        this.properties = properties;
    }

    public IdempotentRequests.Response accept(String clientId, String key, PaymentRequest request) {
        var response = tx.execute(status -> {
            var r = idempotent.once(clientId, key, "POST /payments", request, () -> create(clientId, request));
            crash.reached(CrashPoints.API_BEFORE_COMMIT);
            return r;
        });
        crash.reached(CrashPoints.API_AFTER_COMMIT);
        return response;
    }

    private IdempotentRequests.Result create(String clientId, PaymentRequest r) {
        if (r.sourceAccountId().equals(r.destinationAccountId())) {
            throw ApiException.unprocessable("SAME_ACCOUNT", "Source and destination must be different accounts");
        }
        // Lock first, then read in a new statement, so the balance includes every payment that held the lock before us.
        accounts.lockForSpending(r.sourceAccountId());
        Account source = customer(r.sourceAccountId(), "Source account");
        customer(r.destinationAccountId(), "Destination account");
        if (source.availableMinor() < r.amountMinor()) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS", "The source account does not have enough available funds");
        }
        UUID id = UUID.randomUUID();
        payments.insert(id, clientId, r.sourceAccountId(), r.destinationAccountId(), r.amountMinor(), r.currency(),
                properties.pendingSweepAfter());
        outbox.requestProcessing(id);
        try (var ignored = MDC.putCloseable("paymentId", id.toString())) {
            log.info("Payment accepted");
        }
        return new IdempotentRequests.Result(202, PaymentView.of(payments.find(id).orElseThrow()), id);
    }

    public IdempotentRequests.Response fund(String clientId, String key, UUID accountId, FundRequest request) {
        return tx.execute(status -> idempotent.once(clientId, key, "POST /accounts/" + accountId + "/fund", request, () -> {
            customer(accountId, "Account");
            ledger.post("FUNDING", null, "Account funded",
                    Posting.transfer(Account.SYSTEM_FUNDING, accountId, request.amountMinor(), request.currency()));
            return new IdempotentRequests.Result(201, AccountView.of(accounts.find(accountId).orElseThrow()), null);
        }));
    }

    private Account customer(UUID id, String what) {
        return accounts.find(id).filter(Account::isCustomer).orElseThrow(
                () -> ApiException.unprocessable("ACCOUNT_NOT_FOUND", what + " does not exist"));
    }
}
