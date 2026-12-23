package dev.ledgerline.payments.domain;

public class IllegalTransitionException extends RuntimeException {
    public IllegalTransitionException(PaymentState from, PaymentState to) {
        super("A payment cannot move from " + from + " to " + to);
    }
}
