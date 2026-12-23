package dev.ledgerline.bank;

/** Ways a transfer request can go wrong. The names say whether the money moved. */
public enum Fault {
    /** Recorded as declined. A normal business answer, not an outage. */
    DECLINE,
    /** HTTP 500, nothing recorded. */
    ERROR_BEFORE_APPLY,
    /** The money moves, then HTTP 500. */
    ERROR_AFTER_APPLY,
    /** Hangs, and nothing is ever recorded. */
    TIMEOUT_NEVER_APPLIED,
    /** Hangs, then the money moves: the request was still in flight when the caller gave up. */
    TIMEOUT_APPLIED_LATE,
    /** The money moves, then the response is lost. */
    TIMEOUT_AFTER_APPLY,
    /** The network delivers the same request twice at the same moment. */
    DUPLICATE_DELIVERY
}
