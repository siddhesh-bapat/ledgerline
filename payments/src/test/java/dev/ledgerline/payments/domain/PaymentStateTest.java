package dev.ledgerline.payments.domain;

import static dev.ledgerline.payments.domain.PaymentState.FAILED;
import static dev.ledgerline.payments.domain.PaymentState.NEEDS_REVIEW;
import static dev.ledgerline.payments.domain.PaymentState.PENDING;
import static dev.ledgerline.payments.domain.PaymentState.PROCESSING;
import static dev.ledgerline.payments.domain.PaymentState.SUCCEEDED;
import static dev.ledgerline.payments.domain.PaymentState.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PaymentStateTest {
    /** Written out by hand from the spec, so a change to the enum alone fails. */
    private static final Map<PaymentState, Set<PaymentState>> ALLOWED = Map.of(
            PENDING, Set.of(PROCESSING),
            PROCESSING, Set.of(SUCCEEDED, FAILED, UNKNOWN),
            UNKNOWN, Set.of(SUCCEEDED, FAILED, NEEDS_REVIEW),
            NEEDS_REVIEW, Set.of(SUCCEEDED, FAILED),
            SUCCEEDED, Set.of(),
            FAILED, Set.of());

    @ParameterizedTest
    @EnumSource
    void allowsExactlyTheSpecifiedTransitions(PaymentState from) {
        for (PaymentState to : PaymentState.values()) {
            assertThat(from.canBecome(to)).as("%s -> %s", from, to).isEqualTo(ALLOWED.get(from).contains(to));
        }
    }

    @ParameterizedTest
    @EnumSource
    void onlySucceededAndFailedAreFinal(PaymentState state) {
        assertThat(state.isFinal()).isEqualTo(state == SUCCEEDED || state == FAILED);
    }
}
