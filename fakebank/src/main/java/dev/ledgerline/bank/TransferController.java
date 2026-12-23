package dev.ledgerline.bank;

import dev.ledgerline.bank.TransferStore.Transfer;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class TransferController {
    private static final Logger log = LoggerFactory.getLogger(TransferController.class);

    record TransferRequest(@NotBlank String source, @NotBlank String destination, @NotNull @Positive Long amountMinor,
                           @NotBlank String currency) {
    }

    record Export(List<Transfer> transfers) {
    }

    private final TransferStore store;
    private final FaultPlan faults;

    TransferController(TransferStore store, FaultPlan faults) {
        this.store = store;
        this.faults = faults;
    }

    @PostMapping("/transfers")
    Transfer transfer(@RequestHeader("Idempotency-Key") String key, @Valid @RequestBody TransferRequest request)
            throws InterruptedException {
        FaultPlan.Decision plan = faults.nextTransfer();
        try (var ignored = MDC.putCloseable("paymentId", key)) {
            if (plan.fault() != null) log.info("Injecting {}", plan.fault());
            Thread.sleep(plan.latencyMs());
            return switch (plan.fault()) {
                case null -> apply(key, request, false);
                case DECLINE -> apply(key, request, true);
                case ERROR_BEFORE_APPLY -> throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
                case ERROR_AFTER_APPLY -> {
                    apply(key, request, false);
                    throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
                }
                case TIMEOUT_NEVER_APPLIED -> {
                    Thread.sleep(plan.hangMs());
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
                }
                case TIMEOUT_APPLIED_LATE -> {
                    Thread.sleep(plan.hangMs());
                    yield apply(key, request, false);
                }
                case TIMEOUT_AFTER_APPLY -> {
                    Transfer applied = apply(key, request, false);
                    Thread.sleep(plan.hangMs());
                    yield applied;
                }
                case DUPLICATE_DELIVERY -> {
                    var twin = CompletableFuture.supplyAsync(() -> apply(key, request, false));
                    Transfer mine = apply(key, request, false);
                    twin.join();
                    yield mine;
                }
            };
        }
    }

    private Transfer apply(String key, TransferRequest r, boolean decline) {
        Transfer t = store.apply(key, r, decline);
        if (t.amountMinor() != r.amountMinor() || !t.source().equals(r.source())
                || !t.destination().equals(r.destination()) || !t.currency().equals(r.currency())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Key already used for a different transfer");
        }
        log.info("Transfer {} (request {})", t.status(), t.requestCount());
        return t;
    }

    /** 404 means "not recorded so far". The request may still be in flight. */
    @GetMapping("/transfers/{key}")
    Transfer find(@PathVariable String key) {
        if (faults.nextLookupFails()) throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
        return store.find(key).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/transfers")
    Export export(@RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "1000") int limit) {
        return new Export(store.export(after, Math.clamp(limit, 1, 5000)));
    }
}
