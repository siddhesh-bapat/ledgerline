package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Things outside this repository's code depend on: the OpenAPI document, and the metric names used by Grafana. */
class ContractIT {

    /** To accept an intended change: ./mvnw verify -Dit.test=ContractIT -Dopenapi.update=true */
    @Test
    void committedOpenApiDocumentMatchesTheCode() throws Exception {
        JsonMapper json = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
        Path file = Path.of("..", "docs", "openapi.json");
        try (var system = new TestSystem()) {
            var actual = system.with("server.port", 0).startApi().as(null).get("/v3/api-docs").json();
            if (Boolean.getBoolean("openapi.update")) {
                Files.writeString(file, json.writeValueAsString(actual).replace("\r\n", "\n") + "\n");
            }
            assertThat(json.readTree(Files.readString(file))).isEqualTo(actual);
        }
    }

    @Test
    void metricsUsedByTheGrafanaDashboardExist() throws Exception {
        String dashboard = Files.readString(Path.of("..", "observability", "grafana", "dashboards", "ledgerline.json"));
        var names = java.util.regex.Pattern.compile("(ledgerline_[a-z_]+|http_server_requests_[a-z_]+)").matcher(dashboard)
                .results().map(r -> r.group(1)).distinct().toList();
        assertThat(names).hasSizeGreaterThan(8);
        try (var system = TestSystem.withKafkaAndBank().with("ledgerline.gauge-interval", "200ms")
                .with("ledgerline.rate-limit.enabled", true).with("spring.data.redis.port", 1)) {
            var app = system.start("api", "publisher", "worker", "jobs");
            Http api = TestSystem.client(app);
            system.nextBankFault("ERROR_BEFORE_APPLY");  // so that a retry is counted
            UUID id = api.pay(api.account(100), api.account(0), 10).id();
            system.awaitState(id, "SUCCEEDED");
            Http management = new Http("http://localhost:" + app.getEnvironment().getProperty("local.management.port"), null);
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                String metrics = management.get("/actuator/prometheus").text();
                assertThat(names).allSatisfy(n -> assertThat(metrics).containsPattern("(?m)^" + n + "[{ ]"));
                assertThat(metrics).containsPattern("ledgerline_payments\\{[^}]*state=\"SUCCEEDED\"[^}]*} 1.0");
                assertThat(metrics).containsPattern("(?m)^ledgerline_consumer_lag\\{[^}]*} 0.0");
            });
        }
    }
}
