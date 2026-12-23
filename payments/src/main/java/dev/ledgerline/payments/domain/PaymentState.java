package dev.ledgerline.payments.domain;

import java.util.Set;

/** The payment state machine. Any move that is not listed here is rejected. */
public enum PaymentState {
    PENDING, PROCESSING, SUCCEEDED, FAILED, UNKNOWN, NEEDS_REVIEW;

    private Set<PaymentState> next() {
        return switch (this) {
            case PENDING -> Set.of(PROCESSING);
            case PROCESSING -> Set.of(SUCCEEDED, FAILED, UNKNOWN);
            case UNKNOWN -> Set.of(SUCCEEDED, FAILED, NEEDS_REVIEW);
            case NEEDS_REVIEW -> Set.of(SUCCEEDED, FAILED);
            case SUCCEEDED, FAILED -> Set.of();
        };
    }

    public boolean canBecome(PaymentState target) {
        return next().contains(target);
    }

    public boolean isFinal() {
        return next().isEmpty();
    }

    /** True while workers and the sweeper still own the payment. */
    public boolean isAutomatic() {
        return this == PENDING || this == PROCESSING || this == UNKNOWN;
    }
}
