package t24if;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Stage 2 worker: T24_EVENT_RAW (STATUS=NEW) -> typed event tables.
 *
 * Several Processor threads/JVMs can run at once: rows are CLAIMED with a single UPDATE
 * (NEW -> PROCESSING, CLAIMED_BY = this worker), so two workers never take the same row.
 * Each raw message is loaded in its own transaction: all its typed rows + the status change commit together.
 * With routing.enabled=true the same transaction also queues the events in T24_OUTBOX (see Router), so a message
 * is loaded AND routed, or neither.
 * Rows left in PROCESSING by a crashed worker are released again after processor.stale.minutes.
 */
final class Processor implements Runnable {
    static final AtomicLong DONE = new AtomicLong(), FAILED = new AtomicLong();

    private static final String CLAIM =
        "UPDATE T24_EVENT_RAW SET STATUS='PROCESSING', CLAIMED_BY=?, CLAIMED_AT=SYSTIMESTAMP, ATTEMPTS=ATTEMPTS+1 "
      + "WHERE STATUS='NEW' AND RAW_ID IN (SELECT RAW_ID FROM (SELECT RAW_ID FROM T24_EVENT_RAW WHERE STATUS='NEW' "
      + "ORDER BY RAW_ID) WHERE ROWNUM <= ?)";
    private static final String FETCH =
        "SELECT RAW_ID, ATTEMPTS, PAYLOAD, QUEUE_NAME, RECEIVED_AT FROM T24_EVENT_RAW WHERE STATUS='PROCESSING' AND CLAIMED_BY=? ORDER BY RAW_ID";
    private static final String OK =
        "UPDATE T24_EVENT_RAW SET STATUS='PROCESSED', EVENT_TYPE=?, PROCESSED_AT=SYSTIMESTAMP, CLAIMED_BY=NULL, ERROR_MSG=NULL WHERE RAW_ID=?";
    private static final String ERR =
        "UPDATE T24_EVENT_RAW SET STATUS='ERROR', ERROR_MSG=?, PROCESSED_AT=SYSTIMESTAMP, CLAIMED_BY=NULL WHERE RAW_ID=?";
    private static final String RELEASE =
        "UPDATE T24_EVENT_RAW SET STATUS='NEW', CLAIMED_BY=NULL WHERE STATUS='PROCESSING' "
      + "AND CLAIMED_AT < SYSTIMESTAMP - NUMTODSINTERVAL(?, 'MINUTE')";

    private final Config cfg;
    private final Db db;
    private final Mapping mapping;
    private final AtomicBoolean running;
    private final String worker;
    private final int batch, pollMs, staleMin;
    private final boolean routing;
    private long lastRelease = 0;

    Processor(Config cfg, Db db, Mapping mapping, AtomicBoolean running, int n) {
        this.cfg = cfg; this.db = db; this.mapping = mapping; this.running = running;
        this.worker = host() + ":" + ProcessHandle.current().pid() + ":P" + n + ":" + UUID.randomUUID().toString().substring(0, 8);
        this.batch = Math.max(1, cfg.getInt("processor.batch.size", 50));
        this.pollMs = cfg.getInt("processor.poll.ms", 1000);
        this.staleMin = cfg.getInt("processor.stale.minutes", 10);
        this.routing = cfg.getBool("routing.enabled", true);
    }

    @Override public void run() {
        long backoff = 1000;
        while (running.get()) {
            Connection c = null;
            TypedLoader loader = null;
            Router router = null;
            try {
                c = db.open();
                EventMapper mapper = new EventMapper(mapping);
                loader = new TypedLoader(c, mapping);
                if (routing) {
                    router = new Router(cfg, mapping);
                    router.refreshIfDue(c);   // fails here (messages stay NEW) if the routing tables are missing
                }
                Log.L.info("Processor ready: " + worker + (routing ? " (routing ON)" : " (routing off)"));
                backoff = 1000;
                while (running.get()) {
                    releaseStale(c);
                    if (router != null) router.refreshIfDue(c);
                    int n = claimAndProcess(c, mapper, loader, router);
                    if (n == 0) sleep(pollMs);
                }
            } catch (Exception e) {
                if (!running.get()) break;
                Log.L.log(Level.WARNING, "Processor error (reconnecting in " + backoff + " ms): " + e, e);
                sleep(backoff);
                backoff = Math.min(backoff * 2, 60_000);
            } finally {
                if (loader != null) loader.close();
                if (router != null) router.close();
                Db.rollbackQuietly(c);
                Db.closeQuietly(c);
            }
        }
        Log.L.info("Processor stopped: " + worker);
    }

    /** One round of run(): claim up to processor.batch.size NEW rows, then load each in its own transaction. Package-private: FunctionalTest. */
    int claimAndProcess(Connection c, EventMapper mapper, TypedLoader loader, Router router) throws SQLException {
        int claimed;
        try (PreparedStatement ps = c.prepareStatement(CLAIM)) {
            ps.setString(1, worker);
            ps.setInt(2, batch);
            claimed = ps.executeUpdate();
        }
        c.commit();
        if (claimed == 0) return 0;

        class Item { long id; int attempts; String xml, queue; Timestamp receivedAt; }
        List<Item> items = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(FETCH)) {
            ps.setString(1, worker);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Item it = new Item();
                    it.id = rs.getLong(1); it.attempts = rs.getInt(2); it.xml = rs.getString(3);
                    it.queue = rs.getString(4); it.receivedAt = rs.getTimestamp(5);
                    items.add(it);
                }
            }
        }
        for (Item it : items) {
            try {
                if (it.attempts > 1) loader.deleteExisting(it.id);       // retry after a manual reset: start clean
                EventMapper.Result res = mapper.map(it.id, it.xml == null ? "" : it.xml);
                loader.load(it.id, res);
                // same transaction: an event already in T24_OUTBOX for a route (reprocess/reload) is not queued again
                int queued = router == null ? 0 : router.route(c, it.id, it.queue, it.receivedAt, res);
                try (PreparedStatement ps = c.prepareStatement(OK)) {
                    ps.setString(1, String.join(",", res.eventTypes));
                    ps.setLong(2, it.id);
                    ps.executeUpdate();
                }
                c.commit();
                DONE.incrementAndGet();
                Log.L.fine("Processed raw " + it.id + ": " + res.events + " event(s), " + res.rows.size() + " row(s)"
                        + (router == null ? "" : ", " + queued + " outbox row(s)"));
            } catch (Exception e) {
                Db.rollbackQuietly(c);
                if (e instanceof SQLException && !isValid(c)) throw (SQLException) e;   // DB gone: not this message's fault
                FAILED.incrementAndGet();
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                if (msg.length() > 3900) msg = msg.substring(0, 3900);
                Log.L.warning("Raw " + it.id + " -> ERROR: " + msg);
                try (PreparedStatement ps = c.prepareStatement(ERR)) {
                    ps.setString(1, msg);
                    ps.setLong(2, it.id);
                    ps.executeUpdate();
                }
                c.commit();
            }
        }
        if (claimed > 0) Log.L.info("Processed batch: " + items.size() + " raw message(s) (OK so far: " + DONE.get()
                + ", errors: " + FAILED.get() + ")");
        return items.size();
    }

    /** PROCESSING rows older than processor.stale.minutes back to NEW, at most once a minute. Package-private: FunctionalTest. */
    void releaseStale(Connection c) throws SQLException {
        long now = System.currentTimeMillis();
        if (now - lastRelease < 60_000) return;
        lastRelease = now;
        try (PreparedStatement ps = c.prepareStatement(RELEASE)) {
            ps.setInt(1, staleMin);
            int n = ps.executeUpdate();
            if (n > 0) Log.L.warning("Released " + n + " raw message(s) stuck in PROCESSING for > " + staleMin + " min");
        }
        c.commit();
    }

    private static boolean isValid(Connection c) {
        try { return c.isValid(5); } catch (SQLException e) { return false; }
    }

    private static String host() {
        try { return java.net.InetAddress.getLocalHost().getHostName(); } catch (Exception e) { return "host"; }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
