package t24if;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * T24 Integration Framework event consumer.
 *
 *   dbcheck   test the Oracle connection only (login, tables present?)
 *   check     test DB + MQ connectivity (reads queue depth, touches no message)
 *   browse    copy messages from the queue into T24_EVENT_RAW WITHOUT removing them (safe first test, repeatable)
 *   receive   stage 1 only: MQ -> T24_EVENT_RAW (messages are removed from the queue after the DB commit)
 *   process   stage 2 only: T24_EVENT_RAW -> typed tables
 *   all       receive + process together (normal production mode), + the adapter when adapter.enabled=true
 *   route-dryrun [save] [last N | id ...]   show what routing does with stored messages, each payload as indented JSON
 *             (read-only). With "save": also insert the rows that would be queued into T24_OUTBOX as PENDING (D22)
 *   PARKED (D15, not in the handover; docs/routing/decisions.md): routes. dbcheck and route-dryrun list the routes too
 *   adapter   stage 3 only: T24_OUTBOX -> middleware listeners (handover 9.3). Runs only when adapter.enabled=true;
 *             'all' includes it then too. For a window of its own: set T24IF_ADAPTER_ENABLED=true in that window only
 *   outbox-retry id ...   replay FAILED outbox rows: back to PENDING with ATTEMPTS = 0 (handover 9.4)
 *   stub-webhook [port=8099] [codes=200] [delay=0] [errors=0]   a local stand-in listener for adapter tests (9.7 step 3)
 *   parse f.xml...   map XML file(s) offline and print the rows and the payload preview per job (no DB, no MQ)
 *   selftest  run built-in offline tests against samples/
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); System.exit(2); }
        String mode = args[0].toLowerCase();
        String cfgFile = System.getProperty("config", "config/consumer.properties");
        boolean offline = mode.equals("parse") || mode.equals("selftest") || mode.equals("stub-webhook");
        Config cfg = (offline && !new File(cfgFile).exists()) ? Config.empty() : Config.load(cfgFile);
        Log.init(cfg);
        EventMapper.setTargetZone(cfg.get("timestamps.zone", null));
        try {
            Mapping mapping = Mapping.load(cfg.get("mapping.file", "config/event-mapping.xml"));
            switch (mode) {
                case "parse":    SelfTest.parse(mapping, args); break;
                case "selftest": System.exit(SelfTest.run(mapping, args.length > 1 ? args[1] : "samples") ? 0 : 1); break;
                case "dbcheck":  checkDb(cfg, mapping); break;
                case "check":    check(cfg, mapping); break;
                case "browse":   browse(cfg); break;
                case "receive":  runWorkers(cfg, mapping, true, false, false); break;
                case "process":  runWorkers(cfg, mapping, false, true, false); break;
                case "all":      runWorkers(cfg, mapping, true, true, adapterEnabled(cfg, false)); break;
                case "adapter":  adaptor(cfg, mapping, false, false, true); break;
                case "outbox-retry": Adapter.retry(cfg, args); break;
                case "stub-webhook": StubWebhook.run(args); break;
                case "route-dryrun": Router.dryRun(cfg, mapping, args); break;
                // OUTSIDE CONTRACT (O14, docs/adapter/adapter.md section 3): case "adapter-check": Adapter.check(cfg); break;
                default: usage(); System.exit(2);
            }
        } catch (Exception e) {
            Log.L.log(java.util.logging.Level.SEVERE, "Fatal: " + MqReceiver.describe(e), e);
            System.exit(1);
        }
    }

    private static void adaptor(Config cfg, Mapping mapping, boolean receive, boolean process, boolean adapter) throws Exception {
        try {
            adapterEnabled(cfg, true);
        } catch (IllegalStateException off) {   // a setting, not a failure: one line, no stack trace
            Log.L.severe(off.getMessage());
            System.exit(2);
        }
        runWorkers(cfg, mapping, receive, process, adapter);
    }

    private static void usage() {
        System.err.println("usage: run.bat <dbcheck|check|browse|receive|process|all|adapter|route-dryrun [save] [last N | id ...]"
                + "|outbox-retry id...|stub-webhook [port=8099] [codes=200] [delay=0] [errors=0]|parse file.xml...|selftest>");
        // PARKED (D15): "|routes" after "all"
    }

    /**
     * adapter.enabled (true / false) switches the adapter (handover 9.7). 'run.bat all' starts it only when true;
     * 'run.bat adapter' refuses to start when false (required = true), so nothing is sent by mistake.
     */
    static boolean adapterEnabled(Config cfg, boolean required) {   // package-private: AdapterTest
        boolean on = cfg.getBool("adapter.enabled", false);
        if (!on && required)
            throw new IllegalStateException("adapter.enabled=false: the adapter sends nothing. Set adapter.enabled=true in "
                    + "config/consumer.properties, or for this cmd window only: set T24IF_ADAPTER_ENABLED=true");
        if (!on) Log.L.info("Adapter off (adapter.enabled=false): T24_OUTBOX rows are not sent by this process");
        return on;
    }

    // ------------------------------------------------------------------------------------------
    private static void check(Config cfg, Mapping mapping) throws Exception {
        checkDb(cfg, mapping);
        for (String q : cfg.getList("mq.queues")) MqReceiver.checkQueue(cfg, q);
        Log.L.info("Mapping OK: " + mapping.byName.size() + " event types: " + mapping.byName.keySet());
    }

    private static void checkDb(Config cfg, Mapping mapping) throws Exception {
        Db db = new Db(cfg);
        Log.L.info("Connecting to Oracle: " + db.describe());
        try (Connection c = db.open(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT USER, SYS_CONTEXT('USERENV','DB_NAME'), SYS_CONTEXT('USERENV','SERVICE_NAME') FROM DUAL")) {
                rs.next();
                Log.L.info("DB OK: connected as " + rs.getString(1) + ", db_name=" + rs.getString(2) + ", service=" + rs.getString(3));
            }
            boolean routing = cfg.getBool("routing.enabled", false);
            List<String> want = new ArrayList<>();
            want.add("T24_EVENT_RAW");
            mapping.byName.values().forEach(ev -> ev.all.forEach(t -> want.add(t.name)));
            boolean adapter = cfg.getBool("adapter.enabled", false);
            if (routing || adapter) { want.add("T24_ROUTING"); want.add("T24_OUTBOX"); }
            Set<String> tables = new HashSet<>();
            try (ResultSet rs = st.executeQuery("SELECT table_name FROM user_tables")) {
                while (rs.next()) tables.add(rs.getString(1));
            }
            List<String> missing = new ArrayList<>();
            for (String t : want) if (!tables.contains(t)) missing.add(t);
            if (missing.isEmpty()) Log.L.info("DB tables OK: all " + want.size() + " expected tables exist");
            else Log.L.warning("DB tables MISSING (" + missing.size() + "): " + missing + "  -> run the scripts in sql/");

            if (tables.contains("T24_ROUTING") && tables.contains("T24_OUTBOX")) {
                Router r = new Router(cfg, mapping);
                try {
                    r.load(c);
                    Log.L.info("Routing (routing.enabled=" + routing + "): " + r.describe(true));
                } finally {
                    r.close();
                }
            } else if (!routing && !adapter) {
                Log.L.info("Routing tables not created (sql/30_routing_outbox.sql); fine while routing.enabled=false and adapter.enabled=false");
            }
        }
    }

    private static void browse(Config cfg) throws Exception {
        Db db = new Db(cfg);
        for (String q : cfg.getList("mq.queues")) MqReceiver.browseIntoRaw(cfg, db, q);
    }

    // ------------------------------------------------------------------------------------------
    private static void runWorkers(Config cfg, Mapping mapping, boolean receive, boolean process, boolean adapter) throws Exception {
        Db db = new Db(cfg);
        AtomicBoolean running = new AtomicBoolean(true);
        List<Thread> threads = new ArrayList<>();
        if (receive) {
            int per = Math.max(1, cfg.getInt("mq.receiver.threads", 1));
            for (String q : cfg.getList("mq.queues"))
                for (int i = 1; i <= per; i++)
                    threads.add(new Thread(new MqReceiver(cfg, db, q, running), "recv-" + q + "-" + i));
        }
        if (process && cfg.getBool("processor.enabled", true)) {
            int n = Math.max(1, cfg.getInt("processor.threads", 1));
            for (int i = 1; i <= n; i++)
                threads.add(new Thread(new Processor(cfg, db, mapping, running, i), "proc-" + i));
        }
        if (adapter) {   // stage 3, handover 9.3
            Adapter.Settings as = new Adapter.Settings(cfg);   // checks the adapter.* settings before anything starts
            Webhook.Sender http = new Webhook.Http(as.connectTimeoutMs);
            Adapter.Circuit circuit = new Adapter.Circuit(as.circuitFailures, as.circuitPauseMs, System::currentTimeMillis);
            for (int i = 1; i <= as.threads; i++)
                threads.add(new Thread(new Adapter(as, db, running, i, http, circuit), "adapt-" + i));
        }
        if (threads.isEmpty()) throw new IllegalStateException("Nothing to run (check mq.queues / processor.enabled / adapter.enabled)");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Log.L.info("Shutdown requested - finishing current batches ...");
            running.set(false);
            for (Thread t : threads) try { t.join(30_000); } catch (InterruptedException ignored) { }
        }, "shutdown"));
        for (Thread t : threads) t.start();
        Log.L.info("Started " + threads.size() + " worker thread(s). Press Ctrl+C to stop.");
        for (Thread t : threads) t.join();
    }
}
