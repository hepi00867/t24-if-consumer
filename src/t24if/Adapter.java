package t24if;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Level;

/**
 * Stage 3, the webhook adapter (handover sections 9.3 and 9.4): delivers T24_OUTBOX rows to the middleware listeners.
 * Switched on and off with adapter.enabled (true / false): 'run.bat all' includes it when true, 'run.bat adapter' runs it
 * on its own and refuses to start when false. Restored 1 Dec 2026 (docs/adapter/adapter.md, section 8).
 *
 * Loop, per thread (9.3): claim due rows with one UPDATE (PENDING, or RETRY whose NEXT_ATTEMPT_AT has passed -> SENDING)
 * and commit, then POST each row and record its result in its own commit:
 *   2xx and the body confirms every row         SENT   (9.2: "the body confirms every row"; P1)
 *   2xx with errors > 0 or counts that differ   FAILED, the response body in LAST_ERROR (9.4)
 *   timeout, refused, reset, 408 429 500 502-504 RETRY, NEXT_ATTEMPT_AT = now + backoff; FAILED at MAX_ATTEMPTS (9.4)
 *   401, 403, 404                               FAILED plus a route-level alert (SEVERE "ALERT route ..." line) (9.4)
 *   anything else (400, 422 ...)                FAILED at once (9.4)
 *
 * - Body (9.3, D19): job_id, outbox_id, sent_at and attempt, then the stored PAYLOAD (job_name, event_name, source_raw_id,
 *   row_count, rows). The rows are never parsed or rebuilt here; routing wrote them with the cards tables' column names.
 * - Headers (9.3): Content-Type: application/json, Idempotency-Key: OUTBOX_ID, and the shared-secret header when
 *   adapter.auth.header is set (value from the environment variable T24IF_WEBHOOK_TOKEN; none in UAT, A4).
 * - Where to send (9.1, D16): T24_ROUTING.WEBHOOK_URL, else the setting adapter.target.<TARGET_NAME>.url.
 * - Order (9.3, A7): a row is not claimed while an earlier row of the same JOB_NAME + BUSINESS_KEY is PENDING, SENDING,
 *   RETRY, FAILED or HELD, so a later row never overtakes an earlier one. Other keys keep flowing.
 * - Circuit breaker (9.4): after adapter.circuit.failures temporary failures in a row, a route pauses for
 *   adapter.circuit.pause.ms instead of using up the attempts of every row while its listener is down.
 * - Rows left in SENDING (adapter stopped mid-send) go back to RETRY after adapter.stale.minutes (9.3).
 * - Several adapter threads or JVMs can run together: the claim is a single UPDATE, as in the processor.
 */
final class Adapter implements Runnable {
    static final AtomicLong SENT = new AtomicLong(), RETRIED = new AtomicLong(), FAILED = new AtomicLong();

    /** The values of the CK_T24_OUTBOX_STATUS check constraint (handover 9.2). */
    static final List<String> STATUSES = List.of("PENDING", "SENDING", "SENT", "RETRY", "FAILED", "HELD", "SKIPPED");
    /** A7: an earlier row of the same key in one of these statuses holds a later row ("must not overtake", 9.3). */
    static final List<String> BLOCKING = List.of("PENDING", "SENDING", "RETRY", "FAILED", "HELD");
    /** Handover 9.4: temporary, retried with backoff. */
    static final Set<Integer> RETRY_CODES = Set.of(408, 429, 500, 502, 503, 504);
    /** Handover 9.4: configuration problem, FAILED plus a route-level alert. Every other status is FAILED at once. */
    static final Set<Integer> ALERT_CODES = Set.of(401, 403, 404);
    /** Handover 9.3 headers. */
    static final String CONTENT_TYPE = "application/json", IDEMPOTENCY_HEADER = "Idempotency-Key";
    /** The four envelope fields only the adapter knows; routing leaves them out of PAYLOAD (D19). */
    static final List<String> ADDED_FIELDS = List.of("job_id", "outbox_id", "sent_at", "attempt");
    /** Every 9.3 envelope field; an adapter.envelope.extra field must not reuse one. */
    static final Set<String> ENVELOPE_FIELDS = Set.of("job_id", "job_name", "event_name", "outbox_id", "source_raw_id",
            "sent_at", "attempt", "row_count", "rows");

    // package-private: AdapterTest checks every column against sql/30_routing_outbox.sql
    static final String ROUTES =
        "SELECT ROUTE_ID, JOB_NAME, TARGET_NAME, WEBHOOK_URL, ENABLED, MAX_ATTEMPTS, BACKOFF_INITIAL_MS, BACKOFF_MAX_MS "
      + "FROM T24_ROUTING ORDER BY ROUTE_ID";
    static final String FETCH =
        "SELECT OUTBOX_ID, ROUTE_ID, JOB_NAME, EVENT_NAME, SOURCE_RAW_ID, SOURCE_EVT_SEQ, SOURCE_EVENT_ID, BUSINESS_KEY, "
      + "ATTEMPTS, PAYLOAD FROM T24_OUTBOX WHERE STATUS = 'SENDING' AND CLAIMED_BY = ? ORDER BY OUTBOX_ID";
    static final String MARK_SENT =
        "UPDATE T24_OUTBOX SET STATUS = 'SENT', SENT_AT = SYSTIMESTAMP, LAST_HTTP_STATUS = ?, LAST_ERROR = NULL, "
      + "NEXT_ATTEMPT_AT = NULL, CLAIMED_BY = NULL WHERE OUTBOX_ID = ? AND STATUS = 'SENDING' AND CLAIMED_BY = ?";
    static final String MARK_RETRY =
        "UPDATE T24_OUTBOX SET STATUS = 'RETRY', NEXT_ATTEMPT_AT = SYSTIMESTAMP + NUMTODSINTERVAL(?, 'SECOND'), "
      + "LAST_HTTP_STATUS = ?, LAST_ERROR = ?, CLAIMED_BY = NULL WHERE OUTBOX_ID = ? AND STATUS = 'SENDING' AND CLAIMED_BY = ?";
    static final String MARK_FAILED =
        "UPDATE T24_OUTBOX SET STATUS = 'FAILED', NEXT_ATTEMPT_AT = NULL, LAST_HTTP_STATUS = ?, LAST_ERROR = ?, "
      + "CLAIMED_BY = NULL WHERE OUTBOX_ID = ? AND STATUS = 'SENDING' AND CLAIMED_BY = ?";
    /** Gives back a claimed row that was not sent: the claim's attempt is undone. */
    static final String RELEASE =
        "UPDATE T24_OUTBOX SET STATUS = CASE WHEN ATTEMPTS <= 1 THEN 'PENDING' ELSE 'RETRY' END, "
      + "ATTEMPTS = GREATEST(ATTEMPTS - 1, 0), NEXT_ATTEMPT_AT = SYSTIMESTAMP + NUMTODSINTERVAL(?, 'SECOND'), "
      + "CLAIMED_BY = NULL WHERE OUTBOX_ID = ? AND STATUS = 'SENDING' AND CLAIMED_BY = ?";
    static final String RELEASE_STALE =
        "UPDATE T24_OUTBOX SET STATUS = 'RETRY', NEXT_ATTEMPT_AT = SYSTIMESTAMP, CLAIMED_BY = NULL, LAST_ERROR = ? "
      + "WHERE STATUS = 'SENDING' AND CLAIMED_AT < SYSTIMESTAMP - NUMTODSINTERVAL(?, 'MINUTE')";
    /** Replay (9.4, A17): a FAILED row back to PENDING with ATTEMPTS = 0. HELD is released by routing (D6), SKIPPED is final. */
    static final String REQUEUE =
        "UPDATE T24_OUTBOX SET STATUS = 'PENDING', ATTEMPTS = 0, NEXT_ATTEMPT_AT = NULL, CLAIMED_BY = NULL, "
      + "LAST_HTTP_STATUS = NULL, LAST_ERROR = NULL WHERE OUTBOX_ID = ? AND STATUS = 'FAILED'";
    static final String STATUS_OF = "SELECT STATUS FROM T24_OUTBOX WHERE OUTBOX_ID = ?";
    private static final String DUE =
        "(%1$sSTATUS = 'PENDING' OR (%1$sSTATUS = 'RETRY' AND (%1$sNEXT_ATTEMPT_AT IS NULL OR %1$sNEXT_ATTEMPT_AT <= SYSTIMESTAMP)))";
    /** As the 9.3 example: 2026-11-24T14:30:00+02:00 */
    private static final DateTimeFormatter SENT_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    // ============================================================================================ settings
    /**
     * The adapter.* settings (config/consumer.properties, "Stage 3"), checked once at start-up. The 9.7 list (enabled,
     * batch.size, poll.ms, http.connect/read.timeout.ms, max.attempts, backoff.initial/max.ms, circuit.failures) plus the
     * values 9.3 and 9.4 need without naming a key: threads, stale.minutes, routes.refresh.seconds, backoff.jitter.percent,
     * circuit.pause.ms, auth.header, envelope.extra. Per route only the retry values (T24_ROUTING, 9.1) and the URL.
     */
    static final class Settings {
        final Config cfg;
        final boolean enabled;
        final int threads, batch, pollMs, staleMin, refreshSec, maxAttempts, jitterPct, circuitFailures;
        final long backoffInitialMs, backoffMaxMs, circuitPauseMs, connectTimeoutMs, readTimeoutMs;
        /** The shared-secret header (9.3) and its value from T24IF_WEBHOOK_TOKEN; both null when not configured. */
        final String authHeader, authValue;
        /** adapter.envelope.extra: fixed fields, e.g. the watermark placeholders 9.3 allows while listeners still check them. */
        final List<String[]> extras;
        /**
         * adapter.log.body (default false): also log each request body as sent. For troubleshooting only: the rows hold
         * personal data, which 9.5 point 5 keeps out of logs (user request 2 Dec 2026, A20).
         */
        final boolean logBody;

        Settings(Config cfg) {
            this.cfg = cfg;
            enabled = cfg.getBool("adapter.enabled", false);
            threads = Math.max(1, cfg.getInt("adapter.threads", 1));
            batch = Math.max(1, cfg.getInt("adapter.batch.size", 10));
            pollMs = Math.max(100, cfg.getInt("adapter.poll.ms", 2000));
            staleMin = Math.max(1, cfg.getInt("adapter.stale.minutes", 15));
            refreshSec = Math.max(5, cfg.getInt("adapter.routes.refresh.seconds", 60));
            maxAttempts = Math.max(1, cfg.getInt("adapter.max.attempts", 8));
            backoffInitialMs = Math.max(0, cfg.getInt("adapter.backoff.initial.ms", 30_000));
            backoffMaxMs = Math.max(backoffInitialMs, cfg.getInt("adapter.backoff.max.ms", 3_600_000));
            jitterPct = Math.min(100, Math.max(0, cfg.getInt("adapter.backoff.jitter.percent", 10)));
            circuitFailures = Math.max(0, cfg.getInt("adapter.circuit.failures", 5));
            circuitPauseMs = Math.max(0, cfg.getInt("adapter.circuit.pause.ms", 300_000));
            connectTimeoutMs = Math.max(1, cfg.getInt("adapter.http.connect.timeout.ms", 10_000));
            readTimeoutMs = Math.max(1, cfg.getInt("adapter.http.read.timeout.ms", 30_000));

            String header = cfg.get("adapter.auth.header", null);
            String token = cfg.get("webhook.token", null);   // the environment variable T24IF_WEBHOOK_TOKEN, never the file
            if (header != null && token == null)
                throw new IllegalArgumentException("adapter.auth.header is " + header + " but the environment variable "
                        + "T24IF_WEBHOOK_TOKEN is not set");
            authHeader = header;
            authValue = header == null ? null : token;

            List<String[]> ex = new ArrayList<>();
            String extra = cfg.get("adapter.envelope.extra", null);
            if (extra != null) for (String kv : extra.split(",")) {
                if (kv.trim().isEmpty()) continue;
                int i = kv.indexOf(':');
                String n = i > 0 ? kv.substring(0, i).trim() : "";
                if (n.isEmpty()) throw new IllegalArgumentException("adapter.envelope.extra: '" + kv.trim() + "' is not name:value");
                if (ENVELOPE_FIELDS.contains(n))
                    throw new IllegalArgumentException("adapter.envelope.extra: '" + n + "' is already an envelope field");
                ex.add(new String[]{n, kv.substring(i + 1).trim()});
            }
            extras = List.copyOf(ex);
            logBody = cfg.getBool("adapter.log.body", false);
        }

        String describe() {
            return "threads=" + threads + ", batch=" + batch + ", poll=" + pollMs + " ms, attempts=" + maxAttempts
                 + ", backoff " + backoffInitialMs + ".." + backoffMaxMs + " ms +/-" + jitterPct + "%"
                 + ", circuit=" + (circuitFailures == 0 ? "off" : circuitFailures + " failures -> pause " + circuitPauseMs + " ms")
                 + ", timeouts connect " + connectTimeoutMs + " / read " + readTimeoutMs + " ms"
                 + ", auth header " + (authHeader == null ? "none" : authHeader + " (token set)")
                 + (extras.isEmpty() ? "" : ", extra fields " + extras.size())
                 + (logBody ? ", request bodies LOGGED (adapter.log.body=true)" : "");
        }
    }

    /** One route as the adapter sees it: where its rows go. problem != null: its rows are not claimed. */
    static final class Target {
        final long routeId;
        final String job, name;
        final boolean enabled;
        final int maxAttempts;
        final long backoffInitialMs, backoffMaxMs;
        String url, urlSource, problem;

        Target(long routeId, String job, String name, boolean enabled, int maxAttempts, long backoffInitialMs, long backoffMaxMs) {
            this.routeId = routeId; this.job = job; this.name = name; this.enabled = enabled;
            this.maxAttempts = maxAttempts; this.backoffInitialMs = backoffInitialMs; this.backoffMaxMs = backoffMaxMs;
        }

        String label() { return "route " + routeId + " " + job + " -> " + name; }
    }

    /** Resolves one T24_ROUTING row. Never throws: whatever is wrong ends up in problem, and the route's rows wait. */
    static Target resolve(Settings s, long id, String job, String name, String routeUrl, boolean enabled,
                          Integer maxAttempts, Long backoffInitialMs, Long backoffMaxMs) {
        long init = backoffInitialMs != null ? Math.max(0, backoffInitialMs) : s.backoffInitialMs;
        long max = backoffMaxMs != null ? Math.max(init, backoffMaxMs) : Math.max(init, s.backoffMaxMs);
        Target t = new Target(id, job, name, enabled, maxAttempts != null ? Math.max(1, maxAttempts) : s.maxAttempts, init, max);
        List<String> problems = new ArrayList<>();
        if (!enabled) problems.add("route disabled (ENABLED='N')");   // 9.1: switched off = not sent

        String url = trimToNull(routeUrl);
        if (url != null) t.urlSource = "T24_ROUTING.WEBHOOK_URL";
        else if ((url = s.cfg.get("adapter.target." + name + ".url", null)) != null) t.urlSource = "adapter.target." + name + ".url";
        t.url = url;
        if (url == null) problems.add("no webhook URL: set T24_ROUTING.WEBHOOK_URL or adapter.target." + name + ".url");
        else { String bad = checkUrl(url); if (bad != null) problems.add(bad); }
        t.problem = problems.isEmpty() ? null : String.join("; ", problems);
        return t;
    }

    static String checkUrl(String url) {
        try {
            URI u = new URI(url);
            String scheme = u.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) || u.getHost() == null)
                return "invalid webhook URL [" + url + "]: it must be http:// or https:// with a host";
            return null;
        } catch (URISyntaxException e) {
            return "invalid webhook URL [" + url + "]: " + e.getMessage();
        }
    }

    // ============================================================================================ outcome
    enum Kind { SENT, RETRY, FAILED, ALERT }

    /** The classified result of one send. summary is for the log (never a body), error for LAST_ERROR. */
    static final class Outcome {
        final Kind kind;
        final Integer http;
        final String summary, error;

        Outcome(Kind kind, Integer http, String summary, String error) {
            this.kind = kind; this.http = http; this.summary = summary; this.error = error;
        }
    }

    /** An HTTP answer, as in the 9.4 table. rowCount = the rows sent, which a 2xx body must confirm. */
    static Outcome classify(int status, String body, int rowCount) {
        String b = body == null ? "" : body.trim();
        String summary = "HTTP " + status;
        String error = b.isEmpty() ? summary : summary + ": " + b;
        if (status >= 200 && status < 300) {
            String why = unconfirmed(b, rowCount);
            if (why == null) return new Outcome(Kind.SENT, status, summary, null);
            return new Outcome(Kind.FAILED, status, summary + " but the answer does not confirm every row (" + why + ")",
                    "HTTP " + status + " but the answer does not confirm every row (" + why + "; handover 9.4): "
                    + (b.isEmpty() ? "(empty body)" : b));
        }
        if (ALERT_CODES.contains(status)) return new Outcome(Kind.ALERT, status, summary, error);
        if (RETRY_CODES.contains(status)) return new Outcome(Kind.RETRY, status, summary, error);
        return new Outcome(Kind.FAILED, status, summary, error);
    }

    /**
     * Why a 2xx body does not confirm the rows, or null when it does (P1; 9.2, 9.4, 9.5). The body must be a JSON object
     * with the counts 9.5 names, received, inserted and duplicated, plus errors (0 when absent). Rule (A3): received =
     * rowCount, inserted + duplicated = rowCount, errors = 0.
     * Field names (A3): the UAT listeners answer received_rows and duplicates (seen 2 Dec 2026:
     * {"status":"ok","received_rows":1,"inserted":1,"duplicates":0,"errors":0}). The names first proposed, received and
     * duplicated (StubWebhook, FakeListener), are read too; when a body has both, the proposed name wins.
     */
    static String unconfirmed(String body, int rowCount) {
        if (body == null || body.trim().isEmpty()) return "empty body";
        Object parsed;
        try {
            parsed = Json.parse(body.trim());
        } catch (RuntimeException e) {
            return "the body is not JSON";
        }
        if (!(parsed instanceof Map)) return "the body is not a JSON object";
        Map<?, ?> m = (Map<?, ?>) parsed;
        Long received = whole(first(m, "received", "received_rows")), inserted = whole(first(m, "inserted", "inserted_rows")),
             duplicated = whole(first(m, "duplicated", "duplicates","duplicate_rows")), skipped =whole(first(m, "skipped", "skipped_rows"));
        if (received == null || inserted == null || duplicated == null)
            return "received (or received_rows), inserted and duplicated (or duplicates) must be whole numbers";
        Long errors = m.containsKey("errors") ? whole(m.get("errors")) : Long.valueOf(0);
        if (errors == null) return "errors is not a whole number";
        if (errors > 0) return "errors " + errors;
        if (skipped == null) skipped = 0L;   // absent = 0, like errors: the UAT listeners do not send it (2 Dec)
        if (received != rowCount) return "received " + received + ", sent " + rowCount;
        if (inserted + duplicated + skipped != rowCount)
            return "inserted " + inserted + " + duplicated " + duplicated + " is not the " + rowCount + " sent";
        return null;
    }

    /** A send that got no HTTP answer: transport problems are temporary, anything else is a configuration problem. */
    static Outcome classify(Exception e) {
        String m = e.getMessage() == null ? "" : ": " + e.getMessage();
        String text;
        if (e instanceof HttpConnectTimeoutException) text = "connect timeout (listener host down or a firewall)" + m;
        else if (e instanceof HttpTimeoutException) text = "no answer within adapter.http.read.timeout.ms (the listener may have "
                + "stored the row; the resend is then a duplicate it ignores)" + m;
        else if (e instanceof ConnectException) text = "connection refused or unreachable (listener down or a firewall)" + m;
        else if (e instanceof IOException) text = e.getClass().getSimpleName() + m;
        else if (e instanceof InterruptedException) text = "interrupted while sending";
        else return new Outcome(Kind.ALERT, null, e.toString(), "cannot send: " + e);
        return new Outcome(Kind.RETRY, null, text, text);
    }

    /** Delay before retry number 'attempt' (1 = after the first send): initial * 2^(attempt-1), capped, +/- jitter (9.4). */
    static long backoffMs(int attempt, long initialMs, long maxMs, int jitterPct, double random01) {
        int exp = Math.min(Math.max(attempt - 1, 0), 30);
        double base = Math.min((double) initialMs * (1L << exp), (double) maxMs);
        double jitter = base * jitterPct / 100.0 * (random01 * 2 - 1);
        return Math.max(0, Math.round(Math.min(base + jitter, maxMs)));
    }

    // ============================================================================================ circuit breaker
    /** Per-route pause after consecutive temporary failures (9.4). Shared by the adapter threads of one JVM (A9). */
    static final class Circuit {
        private final int threshold;
        private final long pauseMs;
        private final LongSupplier clock;
        private final Map<Long, Integer> failures = new HashMap<>();
        private final Map<Long, Long> pausedUntil = new HashMap<>();

        Circuit(int threshold, long pauseMs, LongSupplier clock) {
            this.threshold = threshold; this.pauseMs = pauseMs; this.clock = clock;
        }

        synchronized boolean isPaused(long route) {
            Long until = pausedUntil.get(route);
            return until != null && clock.getAsLong() < until;
        }

        /** Milliseconds until the route may send again (0 = not paused). */
        synchronized long remainingMs(long route) {
            Long until = pausedUntil.get(route);
            return until == null ? 0 : Math.max(0, until - clock.getAsLong());
        }

        /** A temporary failure. Returns true when it pauses the route (again, if the first try after a pause fails). */
        synchronized boolean failure(long route) {
            if (threshold <= 0 || pauseMs <= 0) return false;
            int n = failures.merge(route, 1, Integer::sum);
            if (n < threshold) return false;
            pausedUntil.put(route, clock.getAsLong() + pauseMs);
            return true;
        }

        /** The listener answered: the route is healthy again. */
        synchronized void success(long route) {
            failures.remove(route);
            pausedUntil.remove(route);
        }
    }

    // ============================================================================================ one outbox row
    static final class Row {
        long id, routeId, rawId;
        int evtSeq, attempts;
        String job, event, eventId, businessKey, payload;
    }

    /** The 9.3 job_id. Its format is D9 (open): the 9.3 example T24IF-<JOB_NAME>-<OUTBOX_ID>. */
    static String jobId(Row r) { return "T24IF-" + r.job + "-" + r.id; }

    /** What is sent for one row: the body, and the number of rows in it (row_count), which the answer must confirm. */
    static final class Request {
        final String body;
        final int rowCount;

        Request(String body, int rowCount) { this.body = body; this.rowCount = rowCount; }
    }

    /**
     * Builds the request body (9.3, P13): job_id, outbox_id, sent_at, attempt and the adapter.envelope.extra fields, then
     * the stored PAYLOAD unchanged (job_name, event_name, source_raw_id, row_count, rows). PAYLOAD is only checked, never
     * rebuilt. A PAYLOAD that is not that envelope throws IllegalArgumentException: the row is FAILED without a send.
     */
    static Request request(Settings s, Row r, OffsetDateTime now) {
        String p = r.payload == null ? "" : r.payload.trim();
        if (p.isEmpty()) throw new IllegalArgumentException("PAYLOAD is empty");
        Object parsed;
        try {
            parsed = Json.parse(p);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("PAYLOAD is not JSON (" + e.getMessage() + ")");
        }
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("PAYLOAD is not a JSON object");
        Map<?, ?> m = (Map<?, ?>) parsed;
        for (String f : ADDED_FIELDS)
            if (m.containsKey(f)) throw new IllegalArgumentException("PAYLOAD already has \"" + f + "\", which the adapter adds");
        for (String[] kv : s.extras)
            if (m.containsKey(kv[0])) throw new IllegalArgumentException("PAYLOAD already has \"" + kv[0] + "\" (adapter.envelope.extra)");
        if (!(m.get("rows") instanceof List)) throw new IllegalArgumentException("PAYLOAD has no \"rows\" array");
        int n = ((List<?>) m.get("rows")).size();
        Long declared = whole(m.get("row_count"));
        if (n == 0) throw new IllegalArgumentException("PAYLOAD has no rows");
        if (declared == null || declared != n)
            throw new IllegalArgumentException("PAYLOAD row_count is " + m.get("row_count") + " but rows holds " + n);
        if (r.job != null && !r.job.equals(m.get("job_name")))
            throw new IllegalArgumentException("PAYLOAD job_name " + m.get("job_name") + " is not the row's JOB_NAME " + r.job);

        Json j = Json.create().beginObject()
                .name("job_id").value(jobId(r))
                .name("outbox_id").value(r.id)
                .name("sent_at").value(now.format(SENT_AT))
                .name("attempt").value(r.attempts);
        for (String[] kv : s.extras) j.name(kv[0]).value(kv[1]);
        return new Request(j + "," + p.substring(1), n);
    }

    static Map<String, String> headers(Settings s, Row r) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", CONTENT_TYPE);
        h.put(IDEMPOTENCY_HEADER, String.valueOf(r.id));   // 9.3: OUTBOX_ID, the same on every resend
        if (s.authHeader != null) h.put(s.authHeader, s.authValue);
        return h;
    }

    // ============================================================================================ the worker
    private final Settings s;
    private final Db db;
    private final AtomicBoolean running;
    private final String worker;
    private final Webhook.Sender sender;
    private final Circuit circuit;
    private final LongSupplier clock;
    private final DoubleSupplier random;
    private Map<Long, Target> targets = new LinkedHashMap<>();
    private boolean loaded;
    private long lastLoad, lastRelease;
    private String lastSummary = "";

    Adapter(Settings s, Db db, AtomicBoolean running, int n, Webhook.Sender sender, Circuit circuit) {
        this(s, db, running, n, sender, circuit, System::currentTimeMillis, () -> ThreadLocalRandom.current().nextDouble());
    }

    Adapter(Settings s, Db db, AtomicBoolean running, int n, Webhook.Sender sender, Circuit circuit,
            LongSupplier clock, DoubleSupplier random) {
        this.s = s; this.db = db; this.running = running; this.sender = sender; this.circuit = circuit;
        this.clock = clock; this.random = random;
        this.worker = host() + ":" + ProcessHandle.current().pid() + ":A" + n + ":" + UUID.randomUUID().toString().substring(0, 8);
    }

    String worker() { return worker; }

    Map<Long, Target> targets() { return Collections.unmodifiableMap(targets); }

    @Override public void run() {
        long backoff = 1000;
        while (running.get()) {
            Connection c = null;
            try {
                c = db.open();
                refresh(c, true);
                Log.L.info("Adapter ready: " + worker + " (" + s.describe() + ")");
                if (s.logBody)
                    Log.L.warning("adapter.log.body=true: every request body goes into the log, with the personal data of its rows "
                            + "(names, CIF, card and account numbers; handover 9.5 point 5). Switch it off after troubleshooting.");
                backoff = 1000;
                while (running.get()) {
                    releaseStale(c, false);
                    refresh(c, false);
                    if (deliverBatch(c) == 0) sleep(s.pollMs);
                }
            } catch (Exception e) {
                if (!running.get()) break;
                Log.L.log(Level.WARNING, "Adapter error (reconnecting in " + backoff + " ms): " + e, e);
                sleep(backoff);
                backoff = Math.min(backoff * 2, 60_000);
            } finally {
                Db.rollbackQuietly(c);
                Db.closeQuietly(c);
            }
        }
        Log.L.info("Adapter stopped: " + worker);
    }

    /** Re-reads T24_ROUTING every adapter.routes.refresh.seconds (always when force), and logs what changed. */
    void refresh(Connection c, boolean force) throws SQLException {
        long now = clock.getAsLong();
        if (!force && loaded && now - lastLoad < s.refreshSec * 1000L) return;
        targets = loadTargets(c, s);
        loaded = true;
        lastLoad = now;
        String summary = describe(targets.values());
        if (!summary.equals(lastSummary)) {
            Log.L.info("Adapter routes: " + summary);
            lastSummary = summary;
        }
    }

    static Map<Long, Target> loadTargets(Connection c, Settings s) throws SQLException {
        Map<Long, Target> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(ROUTES); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                String job = trimToNull(rs.getString(2)), name = trimToNull(rs.getString(3)), url = rs.getString(4);
                boolean enabled = "Y".equals(trimToNull(rs.getString(5)));
                Long max = nullableLong(rs, 6), init = nullableLong(rs, 7), cap = nullableLong(rs, 8);
                out.put(id, resolve(s, id, job, name, url, enabled, max == null ? null : max.intValue(), init, cap));
            }
            try (PreparedStatement ob = c.prepareStatement("SELECT COUNT(*) FROM T24_OUTBOX WHERE 1 = 0");
                 ResultSet x = ob.executeQuery()) { x.next(); }
        } catch (SQLException e) {
            if (e.getErrorCode() != 942) throw e;   // ORA-00942 table or view does not exist
            throw new SQLException("Routing tables missing: run sql/30_routing_outbox.sql as T24_IF before starting the adapter. "
                    + e.getMessage(), e.getSQLState(), e.getErrorCode(), e);
        }
        return out;
    }

    static String describe(Collection<Target> ts) {
        int send = 0;
        StringBuilder sb = new StringBuilder();
        for (Target t : ts) {
            if (t.problem == null) send++;
            sb.append("\n  ").append(t.problem == null ? "[send] " : "[hold] ").append(t.label());
            if (t.url != null) sb.append("  ").append(t.url);
            if (t.problem != null) sb.append(": ").append(t.problem);
        }
        return ts.size() + " route(s), " + send + " sending" + sb;
    }

    /** The claim (9.3): due rows of the given routes, oldest first, only the earliest unsent row per business key (A7). */
    static String claimSql(int routes) {
        List<String> quoted = new ArrayList<>();
        for (String st : BLOCKING) quoted.add("'" + st + "'");
        return "UPDATE T24_OUTBOX SET STATUS = 'SENDING', CLAIMED_BY = ?, CLAIMED_AT = SYSTIMESTAMP, ATTEMPTS = ATTEMPTS + 1 WHERE "
             + String.format(DUE, "")
             + " AND OUTBOX_ID IN (SELECT OUTBOX_ID FROM (SELECT c.OUTBOX_ID FROM T24_OUTBOX c WHERE "
             + String.format(DUE, "c.")
             + " AND c.ROUTE_ID IN (" + String.join(", ", Collections.nCopies(routes, "?")) + ")"
             + " AND NOT EXISTS (SELECT 1 FROM T24_OUTBOX e WHERE e.JOB_NAME = c.JOB_NAME AND e.BUSINESS_KEY = c.BUSINESS_KEY"
             + " AND e.OUTBOX_ID < c.OUTBOX_ID AND e.STATUS IN (" + String.join(", ", quoted) + "))"
             + " ORDER BY c.OUTBOX_ID) WHERE ROWNUM <= ?)";
    }

    /** Claims, sends and records one batch. Returns the number of rows handled (0 = nothing was due). */
    int deliverBatch(Connection c) throws SQLException {
        List<Long> routes = new ArrayList<>();
        for (Target t : targets.values()) if (t.problem == null && !circuit.isPaused(t.routeId)) routes.add(t.routeId);
        if (routes.isEmpty()) return 0;
        int claimed;
        try (PreparedStatement ps = c.prepareStatement(claimSql(routes.size()))) {
            int i = 1;
            ps.setString(i++, worker);
            for (long id : routes) ps.setLong(i++, id);
            ps.setInt(i, s.batch);
            claimed = ps.executeUpdate();
        }
        c.commit();   // 9.3: the claim is visible to other threads and JVMs before anything is sent
        if (claimed == 0) return 0;

        List<Row> rows = fetch(c);
        int sent = 0, retry = 0, failed = 0, released = 0;
        for (Row r : rows) {
            Target t = targets.get(r.routeId);
            String hold = !running.get() ? "the adapter is stopping"
                    : t == null ? "route " + r.routeId + " is no longer in T24_ROUTING"
                    : t.problem != null ? t.problem
                    : circuit.isPaused(r.routeId) ? "route paused by the circuit breaker" : null;
            if (hold != null) {
                release(c, r, t == null ? 0 : circuit.remainingMs(r.routeId), hold);
                released++;
                continue;
            }
            switch (deliver(c, t, r)) {
                case SENT:  sent++; break;
                case RETRY: retry++; break;
                default:    failed++;
            }
        }
        Log.L.info("Adapter batch: " + rows.size() + " row(s): " + sent + " sent, " + retry + " to retry, " + failed + " failed"
                + (released > 0 ? ", " + released + " put back unsent" : "")
                + " (so far: sent " + SENT.get() + ", retried " + RETRIED.get() + ", failed " + FAILED.get() + ")");
        return rows.size();
    }

    private List<Row> fetch(Connection c) throws SQLException {
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(FETCH)) {
            ps.setString(1, worker);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Row r = new Row();
                    r.id = rs.getLong(1); r.routeId = rs.getLong(2); r.job = rs.getString(3); r.event = rs.getString(4);
                    r.rawId = rs.getLong(5); r.evtSeq = rs.getInt(6); r.eventId = rs.getString(7); r.businessKey = rs.getString(8);
                    r.attempts = rs.getInt(9); r.payload = rs.getString(10);
                    rows.add(r);
                }
            }
        }
        return rows;
    }

    /** Sends one row and records the result in its own transaction. Returns the status the row now has. */
    private Kind deliver(Connection c, Target t, Row r) throws SQLException {
        Outcome o = send(t, r);
        Kind kind = o.kind == Kind.ALERT ? Kind.FAILED : o.kind;
        String error = o.error;
        long delayMs = 0;
        if (kind == Kind.RETRY) {
            if (r.attempts >= t.maxAttempts) {
                kind = Kind.FAILED;
                error = "retries exhausted after " + r.attempts + " attempt(s); last: " + error;
            } else {
                delayMs = backoffMs(r.attempts, t.backoffInitialMs, t.backoffMaxMs, s.jitterPct, random.getAsDouble());
            }
        }
        int n;
        try (PreparedStatement ps = c.prepareStatement(kind == Kind.SENT ? MARK_SENT : kind == Kind.RETRY ? MARK_RETRY : MARK_FAILED)) {
            int i = 1;
            if (kind == Kind.RETRY) ps.setDouble(i++, delayMs / 1000.0);
            if (o.http == null) ps.setNull(i++, Types.NUMERIC); else ps.setInt(i++, o.http);
            if (kind != Kind.SENT) ps.setString(i++, clip(error));
            ps.setLong(i++, r.id);
            ps.setString(i, worker);
            n = ps.executeUpdate();
        }
        c.commit();
        if (n == 0) Log.L.warning("Outbox " + r.id + ": result " + kind + " not recorded, the row was released meanwhile "
                + "(adapter.stale.minutes) and may be sent again");

        // the log carries statuses and counts only, never a request or response body (personal data, 9.5 point 5)
        String row = "Outbox " + r.id + " (" + t.label() + ", key " + r.businessKey + ", attempt " + r.attempts + "/" + t.maxAttempts + "): ";
        switch (kind) {
            case SENT:
                SENT.incrementAndGet();
                // INFO since 2 Dec (A20), so every "sending" line has its result; without the key (a card number for card changes)
                Log.L.info("Outbox " + r.id + ": SENT, " + o.summary + " (job_id " + jobId(r) + ", attempt " + r.attempts + ")");
                break;
            case RETRY:
                RETRIED.incrementAndGet();
                Log.L.warning(row + o.summary + " -> RETRY in " + (delayMs + 500) / 1000 + " s");
                break;
            default:   // 9.4: "Raise an alert when any row is FAILED" (who receives it: A15)
                FAILED.incrementAndGet();
                Log.L.warning("ALERT: " + row + o.summary + " -> FAILED (reason in T24_OUTBOX.LAST_ERROR; replay after the fix: "
                        + "run.bat outbox-retry " + r.id + ")");
        }
        if (o.kind == Kind.RETRY) {
            if (circuit.failure(r.routeId))
                Log.L.warning(t.label() + " paused for " + s.circuitPauseMs / 1000 + " s after " + s.circuitFailures
                        + " temporary failures in a row (adapter.circuit.*); its rows wait");
        } else if (o.kind == Kind.ALERT) {
            Log.L.severe("ALERT " + t.label() + ": " + o.summary + " for outbox " + r.id + ". Every row of this route will fail "
                    + "the same way: check the URL, the listener and its credentials (handover 9.4).");
        } else if (o.http != null) {
            circuit.success(r.routeId);   // the listener answered
        }
        return kind;
    }

    /** Builds the request and POSTs it. A PAYLOAD that is not the 9.3 envelope is FAILED without a send. */
    private Outcome send(Target t, Row r) {
        Request req;
        try {
            req = request(s, r, OffsetDateTime.ofInstant(Instant.ofEpochMilli(clock.getAsLong()), ZoneId.systemDefault()));
        } catch (IllegalArgumentException e) {
            return new Outcome(Kind.FAILED, null, "not sent, the PAYLOAD is not the handover 9.3 envelope (D19)",
                    "not sent: T24_OUTBOX.PAYLOAD is not the handover 9.3 envelope without job_id, outbox_id, sent_at, attempt "
                    + "(D19): " + e.getMessage());
        }
        // Which call this is, before it goes out (a slow listener holds it up to the read timeout). Ids only, no row values:
        // the body holds personal data (9.5 point 5) and is logged only with adapter.log.body=true (A20).
        Log.L.info("Outbox " + r.id + " sending: job_id " + jobId(r) + ", " + t.label() + ", source_raw_id " + r.rawId
                + " evt " + r.evtSeq + ", event " + r.event + " (event_id " + r.eventId + "), attempt " + r.attempts + "/"
                + t.maxAttempts + ", rows " + req.rowCount + ", " + req.body.getBytes(StandardCharsets.UTF_8).length + " bytes");
        if (s.logBody) Log.L.info("Outbox " + r.id + " request body (adapter.log.body=true): " + req.body);
        try {
            Webhook.Response resp = sender.post(t.url, headers(s, r), req.body, s.readTimeoutMs);
            return classify(resp.status, resp.body, req.rowCount);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return classify(e);
        } catch (Exception e) {
            return classify(e);
        }
    }

    /** Puts a claimed row back unsent, without counting the attempt. */
    private void release(Connection c, Row r, long delayMs, String why) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(RELEASE)) {
            ps.setDouble(1, delayMs / 1000.0);
            ps.setLong(2, r.id);
            ps.setString(3, worker);
            ps.executeUpdate();
        }
        c.commit();
        Log.L.fine("Outbox " + r.id + " put back unsent: " + why);
    }

    /** Rows left in SENDING by a stopped adapter go back to RETRY (9.3 stale timeout; checked once a minute unless force). */
    void releaseStale(Connection c, boolean force) throws SQLException {
        long now = clock.getAsLong();
        if (!force && now - lastRelease < 60_000) return;
        lastRelease = now;
        int n;
        try (PreparedStatement ps = c.prepareStatement(RELEASE_STALE)) {
            ps.setString(1, "released after more than " + s.staleMin + " min in SENDING (the adapter stopped or lost the database "
                    + "while sending); the listener may already have it, so the resend can be a duplicate it ignores");
            ps.setInt(2, s.staleMin);
            n = ps.executeUpdate();
        }
        c.commit();
        if (n > 0) Log.L.warning("Released " + n + " outbox row(s) stuck in SENDING for > " + s.staleMin + " min");
    }

    // ============================================================================================ commands
    /** run.bat outbox-retry id ... : replay (9.4). FAILED rows back to PENDING with ATTEMPTS = 0; other statuses are left. */
    static void retry(Config cfg, String[] args) throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i < args.length; i++) ids.add(Long.parseLong(args[i].trim()));
        if (ids.isEmpty()) throw new IllegalArgumentException("usage: run.bat outbox-retry <OUTBOX_ID> [OUTBOX_ID ...]");
        try (Connection c = new Db(cfg).open()) {
            for (String line : requeue(c, ids)) System.out.println(line);
        }
    }

    static List<String> requeue(Connection c, List<Long> ids) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement up = c.prepareStatement(REQUEUE); PreparedStatement st = c.prepareStatement(STATUS_OF)) {
            for (long id : ids) {
                up.setLong(1, id);
                if (up.executeUpdate() == 1) {
                    out.add("outbox " + id + ": PENDING again (ATTEMPTS = 0); the adapter sends it on its next poll");
                    continue;
                }
                st.setLong(1, id);
                try (ResultSet rs = st.executeQuery()) {
                    String status = rs.next() ? rs.getString(1) : null;
                    out.add("outbox " + id + ": " + (status == null ? "not found"
                            : "not changed, its status is " + status + " (only FAILED rows are replayed"
                              + ("HELD".equals(status) ? "; a HELD row is rebuilt by routing, query 18 / V45)" : ")")));
                }
            }
        }
        c.commit();
        return out;
    }

    // ============================================================================================ helpers
    /** A JSON number (Json.parse keeps it as text) or a numeric string, as a whole number; null otherwise. */
    private static Long whole(Object v) {
        if (!(v instanceof String)) return null;
        try {
            return Long.parseLong(((String) v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The value of the first of these keys that the JSON object has; null when it has none of them. */
    private static Object first(Map<?, ?> m, String... keys) {
        for (String k : keys) if (m.containsKey(k)) return m.get(k);
        return null;
    }

    private static Long nullableLong(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static String trimToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private static String clip(String s) {
        return s == null ? null : s.length() > 3900 ? s.substring(0, 3900) : s;
    }

    private static String host() {
        try { return java.net.InetAddress.getLocalHost().getHostName(); } catch (Exception e) { return "host"; }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    // ============================================================================================ OUTSIDE CONTRACT
    // Kept as comments, not compiled (docs/adapter/adapter.md section 3). Restore only with a recorded decision.
    //
    // OUTSIDE CONTRACT (O13, decision A8 open): pause a route after 401/403/404. Handover 9.4 says FAILED plus a
    // route-level alert, no pause. To adopt it: add this method to Circuit, a setting adapter.circuit.pause.on.alert,
    // and call circuit.pause(r.routeId) in deliver() next to the SEVERE "ALERT route" line.
    //     synchronized void pause(long route) {
    //         if (pauseMs > 0) pausedUntil.put(route, clock.getAsLong() + pauseMs);
    //     }
    //
    // OUTSIDE CONTRACT (O14): run.bat adapter-check, the settings, each route's URL and outbox counts, and a TCP connect
    // test of each listener (sends nothing). Not in the handover. To restore: these two methods (imports java.net.Socket,
    // InetSocketAddress, SocketTimeoutException, UnknownHostException, java.util.TreeMap, LinkedHashSet) and in Main:
    // case "adapter-check": Adapter.check(cfg); break;
    //     static final String COUNTS = "SELECT ROUTE_ID, STATUS, COUNT(*) FROM T24_OUTBOX GROUP BY ROUTE_ID, STATUS ORDER BY ROUTE_ID, STATUS";
    //     static void check(Config cfg) throws Exception {
    //         Settings s = new Settings(cfg);
    //         System.out.println("adapter.enabled=" + s.enabled);
    //         System.out.println("Settings: " + s.describe());
    //         Map<Long, Target> targets;
    //         Map<Long, Map<String, Long>> counts = new HashMap<>();
    //         try (Connection c = new Db(cfg).open()) {
    //             targets = loadTargets(c, s);
    //             try (PreparedStatement ps = c.prepareStatement(COUNTS); ResultSet rs = ps.executeQuery()) {
    //                 while (rs.next()) counts.computeIfAbsent(rs.getLong(1), k -> new TreeMap<>()).put(rs.getString(2), rs.getLong(3));
    //             }
    //         }
    //         System.out.println(targets.size() + " route(s):");
    //         for (Target t : targets.values()) {
    //             System.out.println("  " + (t.problem == null ? "[send] " : "[hold] ") + t.label());
    //             System.out.println("         url     " + (t.url == null ? "-" : t.url + "   (from " + t.urlSource + ")"));
    //             if (t.problem != null) System.out.println("         held    " + t.problem);
    //             Map<String, Long> m = counts.get(t.routeId);
    //             System.out.println("         outbox  " + (m == null ? "no rows" : m));
    //         }
    //         System.out.println("Listeners (TCP connect only, no HTTP request is sent):");
    //         Set<String> seen = new LinkedHashSet<>();
    //         for (Target t : targets.values()) {
    //             if (t.url == null || checkUrl(t.url) != null) continue;
    //             URI u = URI.create(t.url);
    //             int port = u.getPort() > 0 ? u.getPort() : u.getScheme().equalsIgnoreCase("https") ? 443 : 80;
    //             String hp = u.getHost() + ":" + port;
    //             if (seen.add(hp)) System.out.println("  " + hp + "  " + tcp(u.getHost(), port, (int) s.connectTimeoutMs));
    //         }
    //     }
    //     static String tcp(String host, int port, int timeoutMs) {
    //         long t0 = System.nanoTime();
    //         try (Socket so = new Socket()) {
    //             so.connect(new InetSocketAddress(host, port), timeoutMs);
    //             return "OPEN (" + (System.nanoTime() - t0) / 1_000_000 + " ms)";
    //         } catch (UnknownHostException e) { return "UNKNOWN HOST";
    //         } catch (SocketTimeoutException e) { return "NO ANSWER within " + timeoutMs + " ms (a firewall, or the host is down)";
    //         } catch (ConnectException e) { return "REFUSED (nothing listens on the port)";
    //         } catch (IOException e) { return "FAILED: " + e; }
    //     }
}
