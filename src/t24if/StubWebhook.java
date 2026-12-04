package t24if;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in webhook listener for testing the adapter without the middleware (handover section 9.7, step 3: "a tiny
 * local server that answers 200, 400 or 500 on demand").
 *
 *   run.bat stub-webhook [port=8099] [codes=200] [delay=0] [errors=0] [host=127.0.0.1] [show-body=false]
 *
 *   codes      HTTP statuses to answer, used in turn: 500,500,200 fails twice, then accepts
 *   delay      ms to wait before answering. More than adapter.http.read.timeout.ms simulates a slow listener or a
 *              lost response: the adapter retries and the stub reports the resend as a duplicate
 *   errors     rows reported as errors in a 2xx answer (default 0). errors=1 is "HTTP 200 with errors above 0, or counts
 *              that do not add up" (9.4): the adapter must mark the row FAILED
 *   host       interface to listen on; 127.0.0.1 (this machine only) unless you need another machine to reach it
 *   show-body  print each request body; off by default because bodies hold customer data
 *
 * A 2xx answer confirms the rows of the request as 9.5 asks (proposal A3): {"received":n,"inserted":n,"duplicated":0,
 * "errors":0}, n = the request's row_count. A request whose Idempotency-Key was seen before answers inserted 0,
 * duplicated n, like a real listener with a unique key.
 */
final class StubWebhook {

    /** One request as the stub received it. Header names are case-insensitive. */
    static final class Request {
        final String method, path, body;
        final Map<String, String> headers;
        final int answered;
        final boolean duplicate;

        Request(String method, String path, Map<String, String> headers, String body, int answered, boolean duplicate) {
            this.method = method; this.path = path; this.headers = headers; this.body = body;
            this.answered = answered; this.duplicate = duplicate;
        }

        String header(String name) { return headers.get(name); }
    }

    private final HttpServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "stub-webhook");
        t.setDaemon(true);
        return t;
    });
    private final int[] codes;
    private final long delayMs;
    private final int errors;
    private final boolean print, showBody;
    private final AtomicInteger count = new AtomicInteger();
    private final Set<String> keys = Collections.synchronizedSet(new HashSet<>());
    private final List<Request> received = Collections.synchronizedList(new ArrayList<>());

    private StubWebhook(String host, int port, int[] codes, long delayMs, int errors, boolean print, boolean showBody)
            throws IOException {
        this.codes = codes; this.delayMs = delayMs; this.errors = errors; this.print = print; this.showBody = showBody;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName(host), port), 50);
        server.createContext("/", this::handle);
        server.setExecutor(pool);
        server.start();
    }

    /** Starts a stub on 127.0.0.1 (port 0 = any free port), quiet: for unit tests. */
    static StubWebhook start(int port, String codes, long delayMs) throws IOException {
        return start(port, codes, delayMs, 0);
    }

    static StubWebhook start(int port, String codes, long delayMs, int errors) throws IOException {
        return new StubWebhook("127.0.0.1", port, parseCodes(codes), delayMs, errors, false, false);
    }

    int port() { return server.getAddress().getPort(); }

    String url() { return "http://127.0.0.1:" + port() + "/webhook"; }

    List<Request> requests() {
        synchronized (received) { return new ArrayList<>(received); }
    }

    void stop() {
        server.stop(0);
        pool.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String body;
            try (InputStream in = ex.getRequestBody()) { body = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k, String.join(",", v)));
            int n = count.incrementAndGet();
            int code = codes[(n - 1) % codes.length];
            String key = headers.get(Adapter.IDEMPOTENCY_HEADER);
            boolean ok = code >= 200 && code < 300;
            boolean duplicate = ok && key != null && !keys.add(key);
            if (delayMs > 0) try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }

            int rows = rowsIn(body);
            received.add(new Request(ex.getRequestMethod(), ex.getRequestURI().getPath(), headers, body, code, duplicate));
            if (print) {
                System.out.println(LocalTime.now().withNano(0) + "  #" + n + "  " + ex.getRequestMethod() + " " + ex.getRequestURI()
                        + "  " + Adapter.IDEMPOTENCY_HEADER + "=" + key + "  " + rows + " row(s)  "
                        + body.getBytes(StandardCharsets.UTF_8).length + " bytes  headers " + headers.keySet()
                        + "  -> " + code + (duplicate ? " (duplicate key)" : "") + (ok && errors > 0 ? " (errors " + errors + ")" : ""));
                if (showBody) System.out.println("      " + body);
            }
            int bad = Math.min(errors, rows);
            String answer = ok
                    ? "{\"received\":" + rows + ",\"inserted\":" + (duplicate ? 0 : rows - bad) + ",\"duplicated\":"
                      + (duplicate ? rows - bad : 0) + ",\"errors\":" + bad + "}"
                    : "{\"received\":" + rows + ",\"inserted\":0,\"duplicated\":0,\"errors\":" + rows
                      + ",\"error\":\"stub answered " + code + "\"}";
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            boolean noBody = code == 204 || code == 304 || code < 200;
            ex.sendResponseHeaders(code, noBody ? -1 : out.length);
            if (!noBody) try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        } finally {
            ex.close();
        }
    }

    /** The number of rows in a 9.3 envelope (its "rows" array); 1 when the body is not one. */
    static int rowsIn(String body) {
        try {
            Object p = Json.parse(body.trim());
            if (p instanceof Map && ((Map<?, ?>) p).get("rows") instanceof List) return ((List<?>) ((Map<?, ?>) p).get("rows")).size();
        } catch (RuntimeException ignored) {
            // not JSON: count it as one row
        }
        return 1;
    }

    static int[] parseCodes(String list) {
        String[] parts = list.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Integer.parseInt(parts[i].trim());
            if (out[i] < 100 || out[i] > 599) throw new IllegalArgumentException("not an HTTP status: " + parts[i].trim());
        }
        return out;
    }

    /** run.bat stub-webhook [port=8099] [codes=200] [delay=0] [errors=0] [host=127.0.0.1] [show-body=false] */
    static void run(String[] args) throws Exception {
        Map<String, String> a = new TreeMap<>();
        for (int i = 1; i < args.length; i++) {
            int eq = args[i].indexOf('=');
            String k = eq > 0 ? args[i].substring(0, eq).trim().toLowerCase() : "";
            if (!Set.of("port", "codes", "delay", "errors", "host", "show-body").contains(k))
                throw new IllegalArgumentException("unknown argument '" + args[i] + "'. Usage: run.bat stub-webhook [port=8099] "
                        + "[codes=200] [delay=0] [errors=0] [host=127.0.0.1] [show-body=false]");
            a.put(k, args[i].substring(eq + 1).trim());
        }
        String host = a.getOrDefault("host", "127.0.0.1");
        int[] codes = parseCodes(a.getOrDefault("codes", "200"));
        StubWebhook stub = new StubWebhook(host, Integer.parseInt(a.getOrDefault("port", "8099")), codes,
                Long.parseLong(a.getOrDefault("delay", "0")), Integer.parseInt(a.getOrDefault("errors", "0")), true,
                Boolean.parseBoolean(a.getOrDefault("show-body", "false")));
        String shown = host.equals("0.0.0.0") ? InetAddress.getLocalHost().getHostName() : host;
        System.out.println("Stub webhook listening on http://" + shown + ":" + stub.port() + "/webhook (any path is accepted)");
        System.out.println("Answers, in turn: " + a.getOrDefault("codes", "200") + ", after " + a.getOrDefault("delay", "0")
                + " ms, errors " + a.getOrDefault("errors", "0") + ". Ctrl+C stops it.");
        System.out.println("Point a route at it, e.g. in the adapter's cmd window before 'run.bat adapter':");
        System.out.println("  set T24IF_ADAPTER_ENABLED=true");
        System.out.println("  set T24IF_ADAPTER_TARGET_CARDS_REPAYMENTS_URL=http://" + shown + ":" + stub.port() + "/webhook");
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { stub.stop(); done.countDown(); }, "stub-shutdown"));
        done.await();
    }
}
