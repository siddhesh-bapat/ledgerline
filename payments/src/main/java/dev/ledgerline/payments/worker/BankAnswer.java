package dev.ledgerline.payments.worker;

/** What one call to the bank told us. */
public sealed interface BankAnswer {
    /** The money moved. */
    record Approved(String reference) implements BankAnswer {
    }

    /** A final business answer: the money did not move and never will. Not retried. */
    record Declined(String reason) implements BankAnswer {
    }

    /** The bank has no record so far. The request may still be on its way. */
    record NotFound() implements BankAnswer {
    }

    /** Timeout, dropped connection or server error. The money may or may not have moved. */
    record NoAnswer(String reason) implements BankAnswer {
    }

    /** The bank's record contradicts ours, or it refuses the request. Retrying cannot help; a person has to look. */
    record Contradiction(String reason) implements BankAnswer {
    }
}
