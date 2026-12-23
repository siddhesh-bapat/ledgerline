package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.config.LedgerlineProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty("ledgerline.roles.jobs")
class ReconciliationJob {
    private final Reconciliation reconciliation;
    private final LedgerlineProperties properties;

    ReconciliationJob(Reconciliation reconciliation, LedgerlineProperties properties) {
        this.reconciliation = reconciliation;
        this.properties = properties;
    }

    @Scheduled(initialDelayString = "${ledgerline.reconciliation.interval:5m}", fixedDelayString = "${ledgerline.reconciliation.interval:5m}")
    void run() {
        reconciliation.run("schedule", properties.reconciliation().gracePeriod());
    }
}
