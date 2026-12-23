import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends payments at a fixed rate and reports what happened to them.
 *
 *   docker compose --profile load run --rm loadtest --rate=100 --seconds=60
 *
 * Requests go out on a schedule, whether or not earlier ones have returned, and each latency is measured from the
 * scheduled time. A client that waits for the previous answer would send less exactly when the server is slow, and
 * so hide the slowness.
 *
 * "Accept" is measured here, by the client. "Finish" is updated_at - created_at as recorded by the server, for
 * payments in a final state. No JSON library: the script must run with nothing but a JDK.
 */
public class LoadTest {
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    static final String API = env("API_URL", "http://localhost:8080");
    static final String KEY = env("LOADTEST_API_KEY", null);
    static final String ADMIN = env("ADMIN_API_KEY", null);

    record Finished(String state, Instant created, Instant updated) {
        double millis() {
            return Duration.between(created, updated).toNanos() / 1e6;
        }
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = new HashMap<>();
        for (String a : args) opts.put(a.replaceFirst("^--", "").split("=")[0], a.substring(a.indexOf('=') + 1));
        int rate = Integer.parseInt(opts.getOrDefault("rate", "100"));
        int seconds = Integer.parseInt(opts.getOrDefault("seconds", "60"));
        int accountCount = Integer.parseInt(opts.getOrDefault("accounts", "200"));
        int warmup = Integer.parseInt(opts.getOrDefault("warmup", "15"));
        boolean faults = Boolean.parseBoolean(opts.getOrDefault("faults", "false"));

        String bankSettings = "{\"seed\":1,\"latencyMinMs\":20,\"latencyMaxMs\":80,\"hangMs\":4000,\"lookupErrorRate\":0,\"rates\":"
                + (faults ? "{\"DECLINE\":0.02,\"ERROR_BEFORE_APPLY\":0.01,\"ERROR_AFTER_APPLY\":0.01,\"TIMEOUT_AFTER_APPLY\":0.005}" : "{}") + "}";
        String bank = env("BANK_URL", null);
        if (bank != null) {
            check(send("PUT", bank + "/admin/faults", env("BANK_ADMIN_KEY", null), null, bankSettings), 200);
        }

        List<String> accounts = new ArrayList<>();
        for (int i = 0; i < accountCount; i++) {
            String id = field(check(send("POST", API + "/accounts", KEY, null, "{\"currency\":\"USD\",\"label\":\"load test\"}"), 201), "id");
            check(send("POST", API + "/accounts/" + id + "/fund", KEY, UUID.randomUUID().toString(),
                    "{\"amountMinor\":100000000,\"currency\":\"USD\"}"), 201);
            accounts.add(id);
        }
        if (warmup > 0) {
            run(accounts, rate, warmup);
            Thread.sleep(3000);
        }

        Run r = run(accounts, rate, seconds);
        long giveUp = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        Map<String, Finished> finished;
        do {
            Thread.sleep(1000);
            finished = finished(r.accepted);
        } while (finished.size() < r.accepted.size() && System.nanoTime() < giveUp);

        double[] accept = r.latencies.stream().mapToDouble(d -> d).sorted().toArray();
        double[] finish = finished.values().stream().mapToDouble(Finished::millis).sorted().toArray();
        Instant first = finished.values().stream().map(Finished::created).min(Instant::compareTo).orElse(Instant.EPOCH);
        Instant last = finished.values().stream().map(Finished::updated).max(Instant::compareTo).orElse(Instant.EPOCH);
        long succeeded = finished.values().stream().filter(f -> f.state.equals("SUCCEEDED")).count();
        int sent = rate * seconds;
        int errors = sent - r.accepted.size();
        String invariants = check(send("GET", API + "/admin/invariants", ADMIN, null, null), 200);

        StringBuilder out = new StringBuilder();
        line(out, "Ledgerline load test, %s", Instant.now());
        line(out, "Command:     LoadTest.java %s", String.join(" ", args));
        line(out, "Machine:     %s, %d CPUs and %.1f GB visible to Docker, everything on this one machine", cpu(),
                Runtime.getRuntime().availableProcessors(), memoryGb());
        line(out, "Runtime:     Java %s, %s %s", System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.version"));
        line(out, "Bank:        %s", bank == null ? "settings not controlled by this run" : bankSettings);
        line(out, "Accounts:    %d", accountCount);
        line(out, "");
        line(out, "Sent:        %d in %d s (target %d/s), after %d s of warm-up", sent, seconds, rate, warmup);
        line(out, "Accepted:    %d, %.1f/s", r.accepted.size(), r.accepted.size() / r.elapsedSeconds);
        line(out, "Errors:      %d, %.3f%% %s", errors, 100.0 * errors / sent, r.failures());
        line(out, "Finished:    %d of %d (%d SUCCEEDED, %d FAILED), %.1f/s from first accepted to last finished", finished.size(),
                r.accepted.size(), succeeded, finished.size() - succeeded,
                finished.size() / Math.max(0.001, Duration.between(first, last).toMillis() / 1000.0));
        line(out, "Invariants:  %s", invariants.startsWith("{\"ok\":true") ? "all hold" : invariants);
        line(out, "");
        line(out, "Milliseconds                      p50       p95       p99       max");
        line(out, "Accept a payment (client)   %s", percentiles(accept));
        line(out, "Finish a payment (server)   %s", percentiles(finish));
        System.out.print(out);

        Path dir = Files.createDirectories(Path.of("results"));
        String name = opts.getOrDefault("name", "rate-" + rate + (faults ? "-faults" : ""));
        Files.writeString(dir.resolve(name + ".txt"), out);
        StringBuilder csv = new StringBuilder("metric,milliseconds\n");
        for (double d : accept) csv.append(String.format(Locale.ROOT, "accept,%.2f%n", d));
        for (double d : finish) csv.append(String.format(Locale.ROOT, "finish,%.2f%n", d));
        Files.writeString(dir.resolve(name + ".csv"), csv.toString().replace("\r", ""));
        if (finished.size() < r.accepted.size() || !invariants.startsWith("{\"ok\":true")) System.exit(1);
        System.exit(0);
    }

    static class Run {
        final ConcurrentLinkedQueue<Double> latencies = new ConcurrentLinkedQueue<>();
        final Map<String, Boolean> accepted = new ConcurrentHashMap<>();
        final Map<String, LongAdder> failed = new ConcurrentHashMap<>();
        double elapsedSeconds;

        String failures() {
            return failed.isEmpty() ? "" : new TreeMap<>(failed).toString();
        }
    }

    static Run run(List<String> accounts, int rate, int seconds) throws Exception {
        Run run = new Run();
        long start = System.nanoTime();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < rate * seconds; i++) {
                long due = start + i * 1_000_000_000L / rate;
                long wait = due - System.nanoTime();
                if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
                pool.submit(() -> pay(accounts, due, run));
            }
        }
        run.elapsedSeconds = (System.nanoTime() - start) / 1e9;
        return run;
    }

    static void pay(List<String> accounts, long due, Run run) {
        var random = ThreadLocalRandom.current();
        int from = random.nextInt(accounts.size());
        int to = (from + 1 + random.nextInt(accounts.size() - 1)) % accounts.size();
        String body = "{\"sourceAccountId\":\"%s\",\"destinationAccountId\":\"%s\",\"amountMinor\":%d,\"currency\":\"USD\"}"
                .formatted(accounts.get(from), accounts.get(to), 1 + random.nextInt(10_000));
        String outcome;
        try {
            var response = send("POST", API + "/payments", KEY, UUID.randomUUID().toString(), body);
            outcome = "HTTP " + response.statusCode();
            if (response.statusCode() == 202) run.accepted.put(field(response.body(), "id"), true);
        } catch (Exception e) {
            outcome = e.getClass().getSimpleName();
        }
        run.latencies.add((System.nanoTime() - due) / 1e6);  // failures count towards latency too
        if (!outcome.equals("HTTP 202")) run.failed.computeIfAbsent(outcome, k -> new LongAdder()).increment();
    }

    static final Pattern PAYMENT = Pattern.compile("\"id\":\"([^\"]+)\"[^}]*?\"state\":\"([A-Z_]+)\"[^}]*?\"createdAt\":\"([^\"]+)\",\"updatedAt\":\"([^\"]+)\"");

    /** Walks the payment list from the newest back until every payment of this run has been seen. */
    static Map<String, Finished> finished(Map<String, Boolean> wanted) throws Exception {
        Map<String, Finished> result = new HashMap<>();
        int seen = 0;
        String before = "";
        while (seen < wanted.size()) {
            String page = check(send("GET", API + "/payments?limit=200" + before, KEY, null, null), 200);
            Matcher m = PAYMENT.matcher(page);
            while (m.find()) {
                if (!wanted.containsKey(m.group(1))) continue;
                seen++;
                if (m.group(2).equals("SUCCEEDED") || m.group(2).equals("FAILED")) {
                    result.put(m.group(1), new Finished(m.group(2), Instant.parse(m.group(3)), Instant.parse(m.group(4))));
                }
            }
            String next = field(page, "nextBefore");
            if (next == null) break;
            before = "&before=" + next;
        }
        return result;
    }

    static HttpResponse<String> send(String method, String url, String key, String idempotencyKey, String body) throws IOException, InterruptedException {
        var r = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + key)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) r.header("Content-Type", "application/json");
        if (idempotencyKey != null) r.header("Idempotency-Key", idempotencyKey);
        return HTTP.send(r.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String check(HttpResponse<String> r, int expected) {
        if (r.statusCode() != expected) throw new IllegalStateException(r.uri() + " returned " + r.statusCode() + ": " + r.body());
        return r.body();
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /** Nearest-rank percentiles: always a value that was really measured. */
    static String percentiles(double[] sorted) {
        if (sorted.length == 0) return "no data";
        StringBuilder s = new StringBuilder();
        for (double p : new double[] {0.50, 0.95, 0.99, 1.0}) {
            s.append(String.format(Locale.ROOT, "%10.1f", sorted[Math.max(0, (int) Math.ceil(p * sorted.length) - 1)]));
        }
        return s.toString();
    }

    static String cpu() throws IOException {
        Path p = Path.of("/proc/cpuinfo");
        if (!Files.exists(p)) return System.getProperty("os.arch");
        return Files.readAllLines(p).stream().filter(l -> l.startsWith("model name")).map(l -> l.split(":")[1].trim()).findFirst().orElse("unknown CPU");
    }

    static double memoryGb() throws IOException {
        Path p = Path.of("/proc/meminfo");
        if (!Files.exists(p)) return 0;
        return Files.readAllLines(p).stream().filter(l -> l.startsWith("MemTotal")).mapToDouble(l -> Double.parseDouble(l.replaceAll("\\D", "")) / 1048576).findFirst().orElse(0);
    }

    static void line(StringBuilder out, String format, Object... args) {
        out.append(String.format(Locale.ROOT, format, args)).append('\n');
    }

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        if (v == null && fallback == null && !name.equals("BANK_URL")) throw new IllegalStateException(name + " is not set");
        return v == null ? fallback : v;
    }
}
