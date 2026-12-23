package dev.ledgerline.payments.domain;

import java.util.List;
import java.util.UUID;

/** A balanced set of ledger entries. Positive amounts credit an account, negative amounts debit it. */
public record Posting(String currency, List<Entry> entries) {

    public record Entry(UUID accountId, long amountMinor) {
        public Entry {
            if (amountMinor == 0) throw new IllegalArgumentException("A ledger entry cannot be zero");
        }
    }

    public Posting {
        entries = List.copyOf(entries);
        if (entries.size() < 2) throw new IllegalArgumentException("A posting needs at least two entries");
        long sum = 0;
        for (Entry e : entries) sum = Math.addExact(sum, e.amountMinor());
        if (sum != 0) throw new IllegalArgumentException("Entries must sum to zero, but sum to " + sum);
    }

    public static Posting transfer(UUID from, UUID to, long amountMinor, String currency) {
        if (amountMinor <= 0) throw new IllegalArgumentException("Amount must be positive");
        if (from.equals(to)) throw new IllegalArgumentException("Accounts must differ");
        return new Posting(currency, List.of(new Entry(from, -amountMinor), new Entry(to, amountMinor)));
    }
}
