package dev.ledgerline.payments.domain;

import java.time.Instant;
import java.util.UUID;

public record Payment(UUID id, UUID sourceAccountId, UUID destinationAccountId, long amountMinor, String currency,
                      PaymentState state, int version, int attemptCount, Instant createdAt, Instant updatedAt) {
}
