package dev.ledgerline.payments.api;

import dev.ledgerline.payments.intake.IdempotentRequests;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

final class Responses {
    private Responses() {
    }

    /** Sends the stored bytes, so a replay is identical to the original response. */
    static ResponseEntity<String> from(IdempotentRequests.Response r) {
        var builder = ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
        if (r.replayed()) builder.header("Idempotent-Replay", "true");
        return builder.body(r.body());
    }
}
