package t24if;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * T24 Integration Framework event consumer.
 *
 *   dbcheck   test the Oracle connection only (login, tables present?)
 *   check     test DB + MQ connectivity (reads queue depth, touches no message)
 *   browse    copy messages from the queue into T24_EVENT_RAW WITHOUT removing them (safe first test, repeatable)
 *   receive   stage 1 only: MQ -> T24_EVENT_RAW (messages are removed from the queue after the DB commit)
 *   process   stage 2 only: T24_EVENT_RAW -> typed tables
 *   all       receive + process together (normal production mode)
 *   parse f.xml...   map XML file(s) offline and print the rows (no DB, no MQ)
 *   selftest  run built-in offline tests against samples/
 */
public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); System.exit(2); }
        String mode = args[0].toLowerCase();
        String cfgFile = System.getProperty("config", "config/consumer.properties");
        boolean offline = mode.equals("parse") || mode.equals("selftest");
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
                case "receive":  runWorkers(cfg, mapping, true, false); break;
                case "process":  runWorkers(cfg, mapping, false, true); break;
                case "all":      runWorkers(cfg, mapping, true, true); break;
                default: usage(); System.exit(2);
            }
        } catch (Exception e) {
            Log.L.log(java.util.logging.Level.SEVERE, "Fatal: " + MqReceiver.describe(e), e);
            System.exit(1);
        }
    }

    private static void usage() {
        System.err.println("usage: run.bat <dbcheck|check|browse|receive|process|all|parse file.xml...|selftest>");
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
            List<String> want = new ArrayList<>();
            want.add("T24_EVENT_RAW");
            mapping.byName.values().forEach(ev -> ev.all.forEach(t -> want.add(t.name)));
            List<String> missing = new ArrayList<>(want);
            try (ResultSet rs = st.executeQuery("SELECT table_name FROM user_tables")) {
                while (rs.next()) missing.remove(rs.getString(1));
            }
            if (missing.isEmpty()) Log.L.info("DB tables OK: all " + want.size() + " expected tables exist");
            else Log.L.warning("DB tables MISSING (" + missing.size() + "): " + missing + "  -> run the scripts in sql/");
        }
    }

    private static void browse(Config cfg) throws Exception {
        Db db = new Db(cfg);
        for (String q : cfg.getList("mq.queues")) MqReceiver.browseIntoRaw(cfg, db, q);
    }

    // ------------------------------------------------------------------------------------------
    private static void runWorkers(Config cfg, Mapping mapping, boolean receive, boolean process) throws Exception {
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
        if (threads.isEmpty()) throw new IllegalStateException("Nothing to run (check mq.queues / processor.enabled)");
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
