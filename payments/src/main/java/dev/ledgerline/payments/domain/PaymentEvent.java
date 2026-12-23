package dev.ledgerline.payments.domain;

import java.time.Instant;

public record PaymentEvent(PaymentState oldState, PaymentState newState, String reason, String actor, Instant at) {
}
