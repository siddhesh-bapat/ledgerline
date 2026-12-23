package dev.ledgerline.payments.domain;

import java.time.Instant;
import java.util.UUID;

public record Account(UUID id, String type, String label, String currency, Instant createdAt,
                      long balanceMinor, long availableMinor) {
    public static final UUID SYSTEM_FUNDING = UUID.fromString("00000000-0000-0000-0000-000000000001");

    public boolean isCustomer() {
        return "CUSTOMER".equals(type);
    }
}
