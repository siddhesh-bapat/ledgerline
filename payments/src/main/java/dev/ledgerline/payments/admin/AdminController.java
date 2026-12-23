package dev.ledgerline.payments.admin;

import dev.ledgerline.payments.api.ApiException;
import dev.ledgerline.payments.api.Views.PaymentView;
import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.domain.Payment;
import dev.ledgerline.payments.domain.PaymentState;
import dev.ledgerline.payments.jobs.Reconciliation;
import dev.ledgerline.payments.store.DeadLetterStore;
import dev.ledgerline.payments.store.PaymentStore;
import dev.ledgerline.payments.worker.Settlement;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
@ConditionalOnBooleanProperty("ledgerline.roles.api")
class AdminController {
    public enum Status { OPEN, REPLAYED }

    public enum Resolution { SUCCEEDED, FAILED }

    public record DeadLetters(List<DeadLetterStore.DeadLetter> deadLetters) {
    }

    public record Runs(List<Reconciliation.Run> runs) {
    }

    /** @param run null if no run has completed yet */
    public record Mismatches(Reconciliation.Run run, List<Reconciliation.Mismatch> mismatches) {
    }

    public record InvariantReport(boolean ok, List<Invariants.Check> checks) {
    }

    public record ResolveRequest(@NotNull Resolution outcome, @NotBlank @Size(max = 500) String reason) {
    }

    private final DeadLetterStore deadLetters;
    private final Reconciliation reconciliation;
    private final Invariants invariants;
    private final PaymentStore payments;
    private final Settlement settlement;
    private final TransactionTemplate tx;
    private final LedgerlineProperties properties;

    AdminController(DeadLetterStore deadLetters, Reconciliation reconciliation, Invariants invariants, PaymentStore payments,
                    Settlement settlement, TransactionTemplate tx, LedgerlineProperties properties) {
        this.deadLetters = deadLetters;
        this.reconciliation = reconciliation;
        this.invariants = invariants;
        this.payments = payments;
        this.settlement = settlement;
        this.tx = tx;
        this.properties = properties;
    }

    @GetMapping("/dead-letters")
    DeadLetters deadLetters(@RequestParam(defaultValue = "OPEN") Status status) {
        return new DeadLetters(deadLetters.list(status.name()));
    }

    @PostMapping("/dead-letters/{id}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Send a dead letter to the workers again")
    DeadLetterStore.DeadLetter replay(@PathVariable long id) {
        if (deadLetters.find(id).isEmpty()) throw ApiException.notFound("Dead letter");
        if (!deadLetters.replay(id)) throw ApiException.conflict("ALREADY_REPLAYED", "This dead letter was already replayed");
        return deadLetters.find(id).orElseThrow();
    }

    @GetMapping("/reconciliation-runs")
    Runs runs() {
        return new Runs(reconciliation.latest(20));
    }

    @PostMapping("/reconciliation-runs")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Compare our ledger with the bank now",
            description = "Differences younger than graceSeconds are ignored, because a payment may still be in progress.")
    Reconciliation.Run reconcile(@RequestParam(required = false) @Min(0) @Max(86400) Long graceSeconds) {
        return reconciliation.run("admin", graceSeconds == null ? properties.reconciliation().gracePeriod()
                : Duration.ofSeconds(graceSeconds));
    }

    @GetMapping("/mismatches")
    @Operation(summary = "Mismatches found by one reconciliation run, by default the latest completed one")
    Mismatches mismatches(@RequestParam(required = false) Long runId) {
        var run = runId == null ? reconciliation.latestCompleted() : reconciliation.find(runId);
        if (run.isEmpty()) {
            if (runId != null) throw ApiException.notFound("Reconciliation run");
            return new Mismatches(null, List.of());
        }
        return new Mismatches(run.get(), reconciliation.mismatches(run.get().id()));
    }

    @GetMapping("/invariants")
    @Operation(summary = "Check that the books are correct right now")
    InvariantReport invariants() {
        var checks = invariants.check();
        return new InvariantReport(checks.stream().allMatch(Invariants.Check::ok), checks);
    }

    @PostMapping("/payments/{id}/resolve")
    @Operation(summary = "Decide a payment that is in NEEDS_REVIEW")
    PaymentView resolve(@PathVariable UUID id, @Valid @RequestBody ResolveRequest request) {
        return tx.execute(status -> {
            Payment p = payments.findForUpdate(id).orElseThrow(() -> ApiException.notFound("Payment"));
            // UNKNOWN may also become SUCCEEDED, but only because the bank said so. People decide NEEDS_REVIEW only.
            if (p.state() != PaymentState.NEEDS_REVIEW) {
                throw ApiException.conflict("NOT_IN_REVIEW", "Only a payment in NEEDS_REVIEW can be resolved by hand");
            }
            settlement.finish(p, PaymentState.valueOf(request.outcome().name()), request.reason(), "admin");
            return PaymentView.of(payments.find(id).orElseThrow());
        });
    }
}
