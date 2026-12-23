package dev.ledgerline.payments.crash;

import java.sql.SQLException;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Kills this process, once, at a crash point armed in the database. {@link Runtime#halt} skips shutdown hooks and
 * finally blocks, so nothing gets a chance to tidy up, just as with a power cut.
 */
@Component
@ConditionalOnBooleanProperty("ledgerline.demo.enabled")
class DemoCrashPoints implements CrashPoints {
    private static final Logger log = LoggerFactory.getLogger(DemoCrashPoints.class);

    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private volatile Set<String> armed;

    DemoCrashPoints(DataSource dataSource, JdbcClient jdbc) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        refresh();
    }

    /** Cached, so that a demo installation does not pay for a query at every crash point. */
    @Scheduled(fixedDelay = 200)
    void refresh() {
        armed = jdbc.sql("SELECT point FROM demo_crash_points WHERE armed").query(String.class).set();
    }

    @Override
    public void reached(String point) {
        if (!armed.contains(point)) return;
        // A connection of its own: the caller may be inside a transaction that is about to die.
        try (var c = dataSource.getConnection();
             var s = c.prepareStatement("UPDATE demo_crash_points SET armed = false, last_crash_at = now() WHERE point = ? AND armed")) {
            s.setString(1, point);
            if (s.executeUpdate() == 0) return;  // another process got there first
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        log.error("DEMO: killing this process at {}", point);
        Runtime.getRuntime().halt(137);
    }
}
