package dev.ledgerline.payments.support;

import dev.ledgerline.payments.LedgerlineApplication;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** One isolated Ledgerline installation. A test starts the roles it needs, as many times as it needs. */
public final class TestSystem implements AutoCloseable {
    public final String databaseUrl = Containers.newDatabase();
    public final JdbcClient db = JdbcClient.create(dataSource(databaseUrl));
    private final Map<String, String> settings = new LinkedHashMap<>();
    private final List<ConfigurableApplicationContext> running = new ArrayList<>();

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

    public List<String> arguments(String... roles) {
        List<String> args = new ArrayList<>();
        settings.forEach((k, v) -> args.add("--" + k + "=" + v));
        for (String role : roles) args.add("--ledgerline.roles." + role + "=true");
        return args;
    }

    public Http startApi() {
        return client(start("api"));
    }

    public static Http client(ConfigurableApplicationContext app) {
        return new Http("http://localhost:" + app.getEnvironment().getProperty("local.server.port"), Http.CLIENT_KEY);
    }

    public long count(String fromClause) {
        return db.sql("SELECT count(*) FROM " + fromClause).query(Long.class).single();
    }

    @Override
    public void close() {
        for (var app : running.reversed()) app.close();
    }
}
