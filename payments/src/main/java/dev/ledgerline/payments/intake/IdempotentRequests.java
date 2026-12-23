package dev.ledgerline.payments.intake;

import dev.ledgerline.payments.api.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs an operation at most once per (client, key), in the same database transaction as the operation itself.
 *
 * <p>The primary key does the concurrency control. A second request with the same key blocks on the INSERT until
 * the first one ends. If the first committed, the second reads its stored response. If it rolled back, nothing
 * was stored and the second runs the operation. So only accepted requests use up a key.
 */
@Component
public class IdempotentRequests {

    /** @param paymentId the payment created, or null if the operation creates none */
    public record Result(int status, Object body, UUID paymentId) {
    }

    /** @param replayed true if this is the stored response of an earlier request */
    public record Response(int status, String body, boolean replayed) {
    }

    private record Stored(String requestHash, Integer responseStatus, String responseBody) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    IdempotentRequests(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** @param operation names the endpoint, so one key cannot be reused across two of them */
    @Transactional(propagation = Propagation.MANDATORY)
    public Response once(String clientId, String key, String operation, Object request, Supplier<Result> work) {
        // Hash the parsed request, not the raw bytes: whitespace and field order do not make a request different.
        String hash = sha256(operation + "\n" + json.writeValueAsString(request));
        int inserted = jdbc.sql("INSERT INTO idempotency_keys (client_id, key, request_hash) VALUES (?, ?, ?) "
                + "ON CONFLICT DO NOTHING").params(clientId, key, hash).update();
        if (inserted == 0) {
            Stored stored = jdbc.sql("SELECT request_hash, response_status, response_body FROM idempotency_keys "
                    + "WHERE client_id = ? AND key = ?").params(clientId, key).query(Stored.class).single();
            if (!stored.requestHash().equals(hash)) {
                throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used for a different request");
            }
            return new Response(stored.responseStatus(), stored.responseBody(), true);
        }
        Result result = work.get();
        String body = json.writeValueAsString(result.body());
        jdbc.sql("UPDATE idempotency_keys SET payment_id = ?, response_status = ?, response_body = ? "
                + "WHERE client_id = ? AND key = ?")
                .params(result.paymentId(), result.status(), body, clientId, key).update();
        return new Response(result.status(), body, false);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
