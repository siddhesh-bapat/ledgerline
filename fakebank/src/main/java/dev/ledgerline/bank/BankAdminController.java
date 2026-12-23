package dev.ledgerline.bank;

import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Remote control for tests and demos. A real bank would have nothing like it. */
@RestController
@RequestMapping("/admin")
class BankAdminController {
    enum Mismatch { ONLY_AT_BANK, ONLY_IN_LEDGER, DIFFERENT_AMOUNT, DIFFERENT_OUTCOME }

    record ForceRequest(Fault fault, Integer count) {
    }

    /** @param key the transfer to tamper with; defaults to the latest approved one */
    record PlantRequest(Mismatch kind, String key) {
    }

    private final FaultPlan faults;
    private final TransferStore store;

    BankAdminController(FaultPlan faults, TransferStore store) {
        this.faults = faults;
        this.store = store;
    }

    @GetMapping("/faults")
    FaultPlan.Settings settings() {
        return faults.settings();
    }

    @PutMapping("/faults")
    FaultPlan.Settings configure(@RequestBody FaultPlan.Settings settings) {
        faults.reset(settings);
        return faults.settings();
    }

    @PostMapping("/faults/next")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void force(@RequestBody ForceRequest r) {
        int count = r.count() == null ? 1 : r.count();
        if (r.fault() == null || count < 1 || count > 1000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        faults.force(r.fault(), count);
    }

    @PostMapping("/mismatches")
    Map<String, String> plant(@RequestBody PlantRequest r) {
        if (r.kind() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Optional<String> key = switch (r.kind()) {
            case ONLY_AT_BANK -> Optional.of(store.plantBankOnly());
            case ONLY_IN_LEDGER -> store.forget(r.key());
            case DIFFERENT_AMOUNT -> store.change("amount_minor = amount_minor + 1", r.key());
            case DIFFERENT_OUTCOME -> store.change("status = 'DECLINED', decline_reason = 'Planted'", r.key());
        };
        return Map.of("key", key.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }
}
