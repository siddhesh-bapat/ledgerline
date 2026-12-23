package dev.ledgerline.payments.crash;

/**
 * Named places where a test or demo can kill the process. In normal operation {@link #reached} does nothing.
 */
public interface CrashPoints {
    String API_BEFORE_COMMIT = "api.before-commit";
    String API_AFTER_COMMIT = "api.after-commit";
    String PUBLISHER_BEFORE_SEND = "publisher.before-send";
    String PUBLISHER_AFTER_SEND = "publisher.after-send";
    String PUBLISHER_AFTER_COMMIT = "publisher.after-commit";
    String WORKER_BEFORE_CLAIM_COMMIT = "worker.before-claim-commit";
    String WORKER_AFTER_CLAIM_COMMIT = "worker.after-claim-commit";
    String WORKER_AFTER_BANK_CALL = "worker.after-bank-call";
    String WORKER_BEFORE_RESULT_COMMIT = "worker.before-result-commit";
    String WORKER_AFTER_RESULT_COMMIT = "worker.after-result-commit";

    void reached(String point);
}
