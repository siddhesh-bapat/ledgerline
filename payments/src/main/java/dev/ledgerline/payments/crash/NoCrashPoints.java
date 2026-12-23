package dev.ledgerline.payments.crash;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "ledgerline.demo.enabled", havingValue = false, matchIfMissing = true)
class NoCrashPoints implements CrashPoints {
    @Override
    public void reached(String point) {
        // Nothing happens outside demos and tests.
    }
}
