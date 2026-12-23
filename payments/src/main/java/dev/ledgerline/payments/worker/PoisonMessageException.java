package dev.ledgerline.payments.worker;

/** A message that can never succeed, however often it is retried. */
public class PoisonMessageException extends RuntimeException {
    public PoisonMessageException(String message) {
        super(message);
    }
}
