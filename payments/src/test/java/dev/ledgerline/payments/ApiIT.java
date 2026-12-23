package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiIT {
    private static TestSystem system;
    private static Http api;

    @BeforeAll
    static void start() {
        system = new TestSystem();
        api = system.startApi();
    }

    @AfterAll
    static void stop() {
        system.close();
    }

    @Test
    void acceptingAPaymentReservesFundsWithoutMovingThem() {
        UUID from = api.account(1000), to = api.account(0);

        var reply = api.pay(from, to, 300);

        assertThat(reply.status()).isEqualTo(202);
        assertThat(reply.json().get("state").asString()).isEqualTo("PENDING");
        var source = api.get("/accounts/" + from).json();
        assertThat(source.get("balanceMinor").asLong()).isEqualTo(1000);
        assertThat(source.get("availableMinor").asLong()).isEqualTo(700);
        assertThat(api.get("/accounts/" + to).json().get("balanceMinor").asLong()).isZero();
        assertThat(system.count("outbox WHERE payment_id = '" + reply.id() + "' AND published_at IS NULL")).isEqualTo(1);
        var history = api.get("/payments/" + reply.id() + "/history").json().get("events");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("newState").asString()).isEqualTo("PENDING");
        assertThat(history.get(0).get("oldState").isNull()).isTrue();
    }

    @Test
    void sameKeyAndBodyReturnsTheOriginalResponse() {
        UUID from = api.account(1000), to = api.account(0);
        var first = api.pay(from, to, 100, "retry-1");
        // Same meaning, different formatting.
        var second = api.post("/payments", "retry-1", """
                { "currency": "USD", "amountMinor": 100,
                  "destinationAccountId": "%s", "sourceAccountId": "%s" }""".formatted(to, from));

        assertThat(second.status()).isEqualTo(202);
        assertThat(second.text()).isEqualTo(first.text());
        assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(second.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(system.count("payments WHERE source_account_id = '" + from + "'")).isEqualTo(1);
    }

    @Test
    void sameKeyWithADifferentBodyIsAConflict() {
        UUID from = api.account(1000), to = api.account(0);
        api.pay(from, to, 100, "reuse-1");
        var reply = api.pay(from, to, 101, "reuse-1");
        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void keysBelongToTheClientThatSentThem() {
        UUID from = api.account(1000), to = api.account(0);
        var mine = api.pay(from, to, 100, "shared-key");
        var theirs = api.as(Http.OTHER_CLIENT_KEY).pay(from, to, 100, "shared-key");
        assertThat(theirs.status()).isEqualTo(202);
        assertThat(theirs.id()).isNotEqualTo(mine.id());
    }

    @Test
    void rejectedPaymentDoesNotUseUpItsKey() {
        UUID from = api.account(0), to = api.account(0);
        var rejected = api.pay(from, to, 100, "try-again");
        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.code()).isEqualTo("INSUFFICIENT_FUNDS");
        api.post("/accounts/" + from + "/fund", "top-up", "{\"amountMinor\":100,\"currency\":\"USD\"}");
        assertThat(api.pay(from, to, 100, "try-again").status()).isEqualTo(202);
    }

    @Test
    void retriedFundingAddsMoneyOnce() {
        UUID account = api.account(0);
        String body = "{\"amountMinor\":500,\"currency\":\"USD\"}";
        var first = api.post("/accounts/" + account + "/fund", "fund-1", body);
        var second = api.post("/accounts/" + account + "/fund", "fund-1", body);
        assertThat(second.text()).isEqualTo(first.text());
        assertThat(api.get("/accounts/" + account).json().get("balanceMinor").asLong()).isEqualTo(500);
        // The key is bound to its endpoint and path as well as its body.
        assertThat(api.post("/accounts/" + api.account(0) + "/fund", "fund-1", body).status()).isEqualTo(409);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "10.5", "10.0", "\"10\"", "null", "1e2", "100000000001", "99999999999999999999"})
    void rejectsAmountsThatAreNotPositiveWholeCents(String amount) {
        UUID from = api.account(1000), to = api.account(0);
        var reply = api.post("/payments", UUID.randomUUID().toString(),
                Http.payment(from, to, 7).replace(":7,", ":" + amount + ","));
        assertThat(reply.status()).as(reply.text()).isEqualTo(400);
        assertThat(reply.code()).isEqualTo("INVALID_REQUEST");
        assertThat(system.count("payments WHERE source_account_id = '" + from + "'")).isZero();
    }

    @Test
    void validatesAccounts() {
        UUID a = api.account(1000);
        assertThat(api.pay(a, a, 1).code()).isEqualTo("SAME_ACCOUNT");
        assertThat(api.pay(a, UUID.randomUUID(), 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.pay(UUID.randomUUID(), a, 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        UUID system = UUID.fromString("00000000-0000-0000-0000-000000000001");
        assertThat(api.pay(system, a, 1).code()).as("system accounts are not payable").isEqualTo("ACCOUNT_NOT_FOUND");
    }

    @Test
    void requiresAnIdempotencyKey() {
        UUID from = api.account(1000), to = api.account(0);
        assertThat(api.pay(from, to, 1, null).status()).isEqualTo(400);
        assertThat(api.pay(from, to, 1, " ").status()).isEqualTo(400);
    }

    @ParameterizedTest
    @CsvSource({"/payments/not-a-uuid,400", "/payments/00000000-0000-0000-0000-00000000dead,404",
            "/accounts/00000000-0000-0000-0000-00000000dead,404", "/payments?state=NOPE,400", "/payments?limit=0,400",
            "/no-such-path,404"})
    void errorsShareOneFormatAndLeakNothing(String path, int status) {
        var reply = api.get(path);
        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(reply.json().path("code").asString()).isNotBlank();
        assertThat(reply.json().path("requestId").asString()).isNotBlank();
        assertThat(reply.text()).doesNotContainIgnoringCase("exception").doesNotContain("java.", "org.", "dev.", "SQL");
    }

    @Test
    void requiresAKnownApiKey() {
        for (String key : new String[] {null, "", "wrong", Http.ADMIN_KEY}) {
            var reply = api.as(key).get("/payments");
            assertThat(reply.status()).isEqualTo(401);
            assertThat(reply.code()).isEqualTo("UNAUTHORIZED");
        }
        assertThat(api.get("/admin/dead-letters").status()).as("client key on an admin path").isEqualTo(401);
        // Path tricks must not slip past the admin check.
        for (String path : new String[] {"//admin/dead-letters", "/x/../admin/dead-letters", "/admin;a=b/dead-letters"}) {
            assertThat(api.get(path).status()).as(path).isIn(400, 401, 404);
        }
    }

    @Test
    void listsNewestFirstInPages() {
        UUID from = api.account(1000), to = api.account(0);
        UUID[] ids = new UUID[5];
        for (int i = 0; i < 5; i++) ids[i] = api.pay(from, to, 1).id();
        var page1 = api.get("/payments?limit=2").json();
        assertThat(page1.get("payments").get(0).get("id").asString()).isEqualTo(ids[4].toString());
        var page2 = api.get("/payments?limit=2&before=" + page1.get("nextBefore").asString()).json();
        assertThat(page2.get("payments").get(0).get("id").asString()).isEqualTo(ids[2].toString());
        assertThat(page2.get("payments").get(1).get("id").asString()).isEqualTo(ids[1].toString());
    }
}
