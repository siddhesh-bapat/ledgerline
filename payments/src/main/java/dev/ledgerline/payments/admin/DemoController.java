package dev.ledgerline.payments.admin;

import dev.ledgerline.payments.api.ApiException;
import dev.ledgerline.payments.crash.CrashPoints;
import dev.ledgerline.payments.store.OutboxStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Breaks things on request. Exists only when ledgerline.demo.enabled is true. */
@RestController
@RequestMapping("/admin/demo")
@ConditionalOnBooleanProperty({"ledgerline.roles.api", "ledgerline.demo.enabled"})
class DemoController {
    public record CrashPoint(String point, boolean armed, Instant lastCrashAt) {
    }

    public record CrashPointList(List<CrashPoint> crashPoints) {
    }

    public record ArmRequest(@NotBlank String point) {
    }

    private static final List<String> POINTS = Arrays.stream(CrashPoints.class.getFields()).map(DemoController::value).toList();

    private final JdbcClient jdbc;
    private final OutboxStore outbox;
    private final TransactionTemplate tx;

    DemoController(JdbcClient jdbc, OutboxStore outbox, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.tx = tx;
    }

    @GetMapping("/crash-points")
    CrashPointList crashPoints() {
        var known = jdbc.sql("SELECT point, armed, last_crash_at FROM demo_crash_points").query(CrashPoint.class).list();
        return new CrashPointList(POINTS.stream().map(p -> known.stream().filter(k -> k.point().equals(p)).findFirst()
                .orElse(new CrashPoint(p, false, null))).toList());
    }

    /** The next process to reach this point dies there. Takes effect within a quarter of a second. */
    @PostMapping("/crash-points")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void arm(@Valid @RequestBody ArmRequest request) {
        if (!POINTS.contains(request.point())) throw ApiException.notFound("Crash point");
        jdbc.sql("INSERT INTO demo_crash_points (point, armed) VALUES (?, true) ON CONFLICT (point) DO UPDATE SET armed = true")
                .param(request.point()).update();
    }

    @PostMapping("/poison-message")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void poison() {
        tx.executeWithoutResult(s -> outbox.add(UUID.randomUUID(), null, "poison", "this is not a payment request"));
    }

    private static String value(Field f) {
        try {
            return (String) f.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
