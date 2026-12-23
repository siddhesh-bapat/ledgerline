package dev.ledgerline.payments.support;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A plain HTTP client, so tests see exactly what a real caller sees. */
public final class Http {
    public static final String CLIENT_KEY = "test-client-key";
    public static final String OTHER_CLIENT_KEY = "test-other-client-key";
    public static final String ADMIN_KEY = "test-admin-key";
    private static final JsonMapper JSON = new JsonMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public record Reply(int status, String text, HttpHeaders headers) {
        public JsonNode json() {
            return JSON.readTree(text);
        }

        public String code() {
            return json().path("code").asString();
        }

        public UUID id() {
            return UUID.fromString(json().path("id").asString());
        }
    }

    private final String base;
    private final String key;

    public Http(String base, String key) {
        this.base = base;
        this.key = key;
    }

    public Http as(String otherKey) {
        return new Http(base, otherKey);
    }

    public Reply get(String path) {
        return send(request(path).GET());
    }

    public Reply post(String path, String idempotencyKey, String body) {
        var r = request(path).header("Content-Type", "application/json");
        if (idempotencyKey != null) r.header("Idempotency-Key", idempotencyKey);
        return send(r.POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    public Reply put(String path, String body) {
        return send(request(path).header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body)));
    }

    public UUID account(long fundedWith) {
        UUID id = post("/accounts", null, "{\"currency\":\"USD\"}").id();
        if (fundedWith > 0) {
            Reply r = post("/accounts/" + id + "/fund", UUID.randomUUID().toString(),
                    "{\"amountMinor\":%d,\"currency\":\"USD\"}".formatted(fundedWith));
            if (r.status() != 201) throw new IllegalStateException(r.toString());
        }
        return id;
    }

    public Reply pay(UUID from, UUID to, long amount, String idempotencyKey) {
        return post("/payments", idempotencyKey, payment(from, to, amount));
    }

    public Reply pay(UUID from, UUID to, long amount) {
        return pay(from, to, amount, UUID.randomUUID().toString());
    }

    public static String payment(UUID from, UUID to, long amount) {
        return "{\"sourceAccountId\":\"%s\",\"destinationAccountId\":\"%s\",\"amountMinor\":%d,\"currency\":\"USD\"}"
                .formatted(from, to, amount);
    }

    private HttpRequest.Builder request(String path) {
        var r = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
        if (key != null) r.header("Authorization", "Bearer " + key);
        return r;
    }

    private static Reply send(HttpRequest.Builder request) {
        try {
            var r = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(r.statusCode(), r.body(), r.headers());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
