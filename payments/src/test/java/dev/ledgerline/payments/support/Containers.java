package dev.ledgerline.payments.support;

import java.sql.DriverManager;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One PostgreSQL and one Kafka per test JVM. Tests stay isolated by using their own databases and topics. */
public final class Containers {
    private static final AtomicInteger COUNTER = new AtomicInteger();

    private Containers() {
    }

    private static final class Postgres {
        static final PostgreSQLContainer INSTANCE = new PostgreSQLContainer("postgres:18.7-alpine")
                .withCommand("postgres", "-c", "max_connections=300", "-c", "fsync=off");

        static {
            INSTANCE.start();
        }
    }

    private static final class Kafka {
        static final KafkaContainer INSTANCE = new KafkaContainer("apache/kafka:4.4.0")
                .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
                .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");

        static {
            INSTANCE.start();
        }
    }

    public static String kafka() {
        return Kafka.INSTANCE.getBootstrapServers();
    }

    public static KafkaContainer kafkaContainer() {
        return Kafka.INSTANCE;
    }

    public static String user() {
        return Postgres.INSTANCE.getUsername();
    }

    public static String password() {
        return Postgres.INSTANCE.getPassword();
    }

    /** Creates an empty database and returns its JDBC URL. */
    public static String newDatabase() {
        String name = "t" + COUNTER.incrementAndGet();
        try (var c = DriverManager.getConnection(Postgres.INSTANCE.getJdbcUrl(), user(), password());
             var s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return "jdbc:postgresql://" + Postgres.INSTANCE.getHost() + ":" + Postgres.INSTANCE.getMappedPort(5432) + "/" + name;
    }

    public static String unique(String prefix) {
        return prefix + "-" + COUNTER.incrementAndGet();
    }
}
