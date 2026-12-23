package dev.ledgerline.payments.api;

import dev.ledgerline.payments.domain.Account;
import dev.ledgerline.payments.domain.Payment;
import dev.ledgerline.payments.domain.PaymentEvent;
import dev.ledgerline.payments.domain.PaymentState;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response bodies. */
public final class Views {
    /** One billion dollars. Far below the point where sums could overflow a bigint. */
    static final long MAX_AMOUNT = 100_000_000_000L;

    private Views() {
    }

    public record CreateAccountRequest(@Size(max = 60) String label, @NotNull @Pattern(regexp = "USD") String currency) {
    }

    public record FundRequest(@NotNull @Positive @Max(MAX_AMOUNT) Long amountMinor,
                              @NotNull @Pattern(regexp = "USD") String currency) {
    }

    public record PaymentRequest(@NotNull UUID sourceAccountId, @NotNull UUID destinationAccountId,
                                 @NotNull @Positive @Max(MAX_AMOUNT) Long amountMinor,
                                 @NotNull @Pattern(regexp = "USD") String currency) {
    }

    public record AccountView(UUID id, String type, String label, String currency, long balanceMinor,
                              long availableMinor, Instant createdAt) {
        public static AccountView of(Account a) {
            return new AccountView(a.id(), a.type(), a.label(), a.currency(), a.balanceMinor(), a.availableMinor(),
                    a.createdAt());
        }
    }

    public record PaymentView(UUID id, UUID sourceAccountId, UUID destinationAccountId, long amountMinor,
                              String currency, PaymentState state, int attemptCount, Instant createdAt, Instant updatedAt) {
        public static PaymentView of(Payment p) {
            return new PaymentView(p.id(), p.sourceAccountId(), p.destinationAccountId(), p.amountMinor(),
                    p.currency(), p.state(), p.attemptCount(), p.createdAt(), p.updatedAt());
        }
    }

    /** @param nextBefore pass as {@code before} to get the next page; null on the last page */
    public record PaymentPage(List<PaymentView> payments, UUID nextBefore) {
    }

    public record PaymentHistory(UUID paymentId, List<PaymentEvent> events) {
    }

    public record AccountList(List<AccountView> accounts) {
    }
}
