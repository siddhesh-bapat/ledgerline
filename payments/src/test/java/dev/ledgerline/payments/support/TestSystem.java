package dev.ledgerline.payments.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.ledgerline.bank.FakeBankApplication;
import dev.ledgerline.payments.LedgerlineApplication;
import dev.ledgerline.payments.admin.Invariants;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** One isolated Ledgerline installation. A test starts the roles it needs, as many times as it needs. */
public final class TestSystem implements AutoCloseable {
    public static final String BANK_ADMIN_KEY = "test-bank-admin-key";
    private static final String BANK_KEY = "test-bank-key";

    public final String databaseUrl = Containers.newDatabase();
    public final JdbcClient db = JdbcClient.create(dataSource(databaseUrl));
    public final String topic = Containers.unique("payments");
    public JdbcClient bankDb;
    private String bankUrl;
    private final Map<String, String> settings = new LinkedHashMap<>();
    private final List<ConfigurableApplicationContext> running = new ArrayList<>();
    private final List<ChildProcess> children = new ArrayList<>();

    /** Only the database and the API: no Kafka, no bank. */
    public TestSystem() {
        settings.put("server.port", "0");
        settings.put("management.server.port", "0");
        settings.put("spring.datasource.url", databaseUrl);
        settings.put("spring.datasource.username", Containers.user());
        settings.put("spring.datasource.password", Containers.password());
        settings.put("ledgerline.admin-key", Http.ADMIN_KEY);
        settings.put("ledgerline.client-keys.test", Http.CLIENT_KEY);
        settings.put("ledgerline.client-keys.other", Http.OTHER_CLIENT_KEY);
        settings.put("ledgerline.rate-limit.enabled", "false");
    }

    /** Adds Kafka and a fake bank, with every waiting time cut down so that recovery takes seconds. */
    public static TestSystem withKafkaAndBank() {
        TestSystem s = new TestSystem();
        s.startBank();
        s.settings.put("spring.kafka.bootstrap-servers", Containers.kafka());
        s.settings.put("spring.kafka.consumer.properties[session.timeout.ms]", "6000");
        s.settings.put("spring.kafka.consumer.properties[heartbeat.interval.ms]", "1000");
        s.settings.put("ledgerline.kafka.topic", s.topic);
        s.settings.put("ledgerline.kafka.dead-letter-topic", s.topic + ".dlt");
        s.settings.put("ledgerline.kafka.consumer-group", s.topic);
        s.settings.put("ledgerline.kafka.partitions", "4");
        s.settings.put("ledgerline.worker.concurrency", "4");
        s.settings.put("ledgerline.worker.retry-base", "100ms");
        s.settings.put("ledgerline.worker.retry-max", "1s");
        s.settings.put("ledgerline.sweep-after", "3s");
        s.settings.put("ledgerline.pending-sweep-after", "4s");
        s.settings.put("ledgerline.sweeper-interval", "100ms");
        s.settings.put("ledgerline.bank.url", s.bankUrl);
        s.settings.put("ledgerline.bank.api-key", BANK_KEY);
        s.settings.put("ledgerline.bank.read-timeout", "500ms");
        s.settings.put("ledgerline.reconciliation.interval", "1h");
        return s;
    }

    private void startBank() {
        String url = Containers.newDatabase();
        bankDb = JdbcClient.create(dataSource(url));
        var app = FakeBankApplication.builder().run("--server.port=0", "--management.server.port=0",
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + Containers.user(),
                "--spring.datasource.password=" + Containers.password(),
                "--bank.api-key=" + BANK_KEY, "--bank.admin-key=" + BANK_ADMIN_KEY);
        running.add(app);
        bankUrl = url(app);
        bankFaults(1, 0, "{}");
    }

    public static DataSource dataSource(String url) {
        return new DriverManagerDataSource(url, Containers.user(), Containers.password());
    }

    public TestSystem with(String key, Object value) {
        settings.put(key, value.toString());
        return this;
    }

    public ConfigurableApplicationContext start(String... roles) {
        var app = new SpringApplicationBuilder(LedgerlineApplication.class).web(WebApplicationType.SERVLET)
                .run(arguments(roles).toArray(String[]::new));
        running.add(app);
        return app;
    }

    /** Starts the roles in their own JVM, which can be killed without mercy. */
    public ChildProcess startProcess(String... roles) {
        var child = ChildProcess.start(LedgerlineApplication.class, arguments(roles));
        children.add(child);
        return child;
    }

    private List<String> arguments(String... roles) {
        List<String> args = new ArrayList<>();
        settings.forEach((k, v) -> args.add("--" + k + "=" + v));
        for (String role : roles) args.add("--ledgerline.roles." + role + "=true");
        return args;
    }

    public Http startApi() {
        return client(start("api"));
    }

    public static Http client(ConfigurableApplicationContext app) {
        return new Http(url(app), Http.CLIENT_KEY);
    }

    private static String url(ConfigurableApplicationContext app) {
        return "http://localhost:" + app.getEnvironment().getProperty("local.server.port");
    }

    public Http bankAdmin() {
        return new Http(bankUrl, BANK_ADMIN_KEY);
    }

    /** Hangs last one second, twice the worker's timeout. */
    public void bankFaults(long seed, double lookupErrorRate, String rates) {
        var r = bankAdmin().put("/admin/faults", ("{\"seed\":%d,\"latencyMinMs\":0,\"latencyMaxMs\":10,\"hangMs\":1000,"
                + "\"lookupErrorRate\":%s,\"rates\":%s}").formatted(seed, lookupErrorRate, rates));
        assertThat(r.status()).as(r.text()).isEqualTo(200);
    }

    public void nextBankFault(String fault) {
        var r = bankAdmin().post("/admin/faults/next", null, "{\"fault\":\"" + fault + "\"}");
        assertThat(r.status()).isEqualTo(204);
    }

    public void arm(String crashPoint) {
        db.sql("INSERT INTO demo_crash_points (point, armed) VALUES (?, true) ON CONFLICT (point) DO UPDATE SET armed = true")
                .param(crashPoint).update();
    }

    public long count(String fromClause) {
        return db.sql("SELECT count(*) FROM " + fromClause).query(Long.class).single();
    }

    public String state(UUID payment) {
        return db.sql("SELECT state FROM payments WHERE id = ?").param(payment).query(String.class).single();
    }

    public void awaitState(UUID payment, String state) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertThat(state(payment)).isEqualTo(state));
    }

    public void awaitAllFinal() {
        await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(count("payments WHERE state NOT IN ('SUCCEEDED', 'FAILED')")).isZero());
    }

    /**
     * The promise this project makes. Our own books are consistent, every payment a client was told about exists and
     * is finished, and the bank moved money exactly for the payments we call SUCCEEDED, once each.
     */
    public void assertNothingLostOrDoubled(ConfigurableApplicationContext app, Collection<UUID> accepted) {
        assertThat(app.getBean(Invariants.class).check()).allSatisfy(c ->
                assertThat(c.violations()).as(c.description()).isZero());
        Set<UUID> known = db.sql("SELECT id FROM payments WHERE state IN ('SUCCEEDED', 'FAILED')").query(UUID.class).set();
        assertThat(known).as("accepted payments that are finished").containsAll(accepted);
        Set<String> succeeded = db.sql("SELECT id || ':' || amount_minor FROM payments WHERE state = 'SUCCEEDED'")
                .query(String.class).set();
        List<String> moved = bankDb.sql("SELECT idempotency_key || ':' || amount_minor FROM transfers WHERE status = 'APPROVED'")
                .query(String.class).list();
        assertThat(moved).as("transfers at the bank").containsExactlyInAnyOrderElementsOf(succeeded);
    }

    @Override
    public void close() {
        children.forEach(ChildProcess::kill);
        for (var app : running.reversed()) app.close();
    }
}
