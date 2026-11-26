package t24if;

import com.ibm.mq.MQException;
import com.ibm.mq.MQGetMessageOptions;
import com.ibm.mq.MQMessage;
import com.ibm.mq.MQPutMessageOptions;
import com.ibm.mq.MQQueue;
import com.ibm.mq.MQQueueManager;
import com.ibm.mq.constants.MQConstants;

import java.sql.Connection;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stage 1 worker: MQ -> T24_EVENT_RAW.
 *
 * Unit of work per batch:  MQGET (syncpoint) x N  ->  INSERT raw rows  ->  DB commit  ->  MQ commit.
 * If anything fails before the DB commit, both sides roll back and the messages stay on the queue.
 * If the process dies between DB commit and MQ commit the messages are redelivered and the unique key
 * on (QMGR, QUEUE_NAME, MSG_ID) turns the second insert into a no-op. No loss, no duplicates.
 */
final class MqReceiver implements Runnable {
    static final AtomicLong TOTAL = new AtomicLong();

    private final Config cfg;
    private final Db db;
    private final String queueName;
    private final AtomicBoolean running;
    private final int batchSize, waitMs, backoutThreshold;
    private final String backoutQueue;

    private long lastDbCheck = 0;
    private MQQueueManager qm;
    private MQQueue queue, backoutQ;
    private Connection conn;

    MqReceiver(Config cfg, Db db, String queueName, AtomicBoolean running) {
        this.cfg = cfg; this.db = db; this.queueName = queueName; this.running = running;
        this.batchSize = Math.max(1, cfg.getInt("mq.batch.size", 20));
        this.waitMs = cfg.getInt("mq.wait.ms", 5000);
        this.backoutQueue = cfg.get("mq.backout.queue", null);
        this.backoutThreshold = cfg.getInt("mq.backout.threshold", 0);
    }

    // ---------------------------------------------------------------- connection helpers
    static MQQueueManager connect(Config cfg) throws MQException {
        Hashtable<String, Object> p = new Hashtable<>();
        p.put(MQConstants.TRANSPORT_PROPERTY, MQConstants.TRANSPORT_MQSERIES_CLIENT);
        p.put(MQConstants.HOST_NAME_PROPERTY, cfg.require("mq.host"));
        p.put(MQConstants.PORT_PROPERTY, cfg.getInt("mq.port", 1414));
        p.put(MQConstants.CHANNEL_PROPERTY, cfg.require("mq.channel"));
        p.put(MQConstants.CCSID_PROPERTY, cfg.getInt("mq.ccsid", 819));
        String user = cfg.get("mq.user", null);
        if (user != null) {
            p.put(MQConstants.USER_ID_PROPERTY, user);
            p.put(MQConstants.PASSWORD_PROPERTY, cfg.get("mq.password", ""));     // T24IF_MQ_PASSWORD
        }
        String cipher = cfg.get("mq.ssl.cipherSuite", null);
        if (cipher != null) p.put(MQConstants.SSL_CIPHER_SUITE_PROPERTY, cipher);
        return new MQQueueManager(cfg.require("mq.qmgr"), p);
    }

    static void closeQuietly(MQQueue q) {
        if (q != null) try { q.close(); } catch (Exception ignored) { }
    }

    static void closeQuietly(MQQueueManager m) {
        if (m != null) try { m.disconnect(); } catch (Exception ignored) { }
    }

    static MqMsg toMsg(String qmgr, String queue, MQMessage m) throws java.io.IOException {
        byte[] data = new byte[m.getDataLength()];
        m.readFully(data);
        Timestamp t = m.putDateTime == null ? null : new Timestamp(m.putDateTime.getTimeInMillis());
        return new MqMsg(qmgr, queue, m.messageId, m.correlationId, t, m.format, m.characterSet, m.encoding,
                         m.backoutCount, data);
    }

    // ---------------------------------------------------------------- consume mode
    @Override public void run() {
        long backoff = 1000;
        while (running.get()) {
            try {
                open();
                Log.L.info("Receiver ready: queue " + queueName + " on " + cfg.get("mq.qmgr", "?")
                         + ", DB " + db.describe() + ", batch=" + batchSize);
                backoff = 1000;
                consumeLoop();
            } catch (Exception e) {
                if (!running.get()) break;
                Log.L.log(java.util.logging.Level.WARNING, "Receiver error on " + queueName + " (will reconnect in "
                          + backoff + " ms): " + describe(e), e);
                close();
                sleep(backoff);
                backoff = Math.min(backoff * 2, 60_000);
            }
        }
        close();
        Log.L.info("Receiver stopped: " + queueName);
    }

    private void open() throws Exception {
        close();
        conn = db.open();
        qm = connect(cfg);
        queue = qm.accessQueue(queueName, MQConstants.MQOO_INPUT_SHARED | MQConstants.MQOO_FAIL_IF_QUIESCING);
        if (backoutQueue != null && backoutThreshold > 0) {
            backoutQ = qm.accessQueue(backoutQueue, MQConstants.MQOO_OUTPUT | MQConstants.MQOO_FAIL_IF_QUIESCING);
        }
    }

    private void close() {
        closeQuietly(queue); closeQuietly(backoutQ); closeQuietly(qm);
        Db.closeQuietly(conn);
        queue = null; backoutQ = null; qm = null; conn = null;
    }

    private void consumeLoop() throws Exception {
        String qmName = cfg.require("mq.qmgr");
        while (running.get()) {
            List<MqMsg> batch = new ArrayList<>();
            // Idle DB connections are often dropped by firewalls: test it BEFORE taking a message off the queue.
            if (System.currentTimeMillis() - lastDbCheck > 30_000) {
                if (!conn.isValid(5)) throw new java.sql.SQLException("Oracle connection is no longer valid");
                lastDbCheck = System.currentTimeMillis();
            }
            try {
                MqMsg m = get(true, qmName);
                if (m == null) continue;                       // idle: nothing taken, nothing to commit
                batch.add(m);
                while (batch.size() < batchSize) {
                    m = get(false, qmName);
                    if (m == null) break;
                    batch.add(m);
                }
                divertPoison(batch);
                int stored = RawStore.insert(conn, batch);
                conn.commit();                                 // 1) data is durable in Oracle ...
                qm.commit();                                   // 2) ... only now remove from MQ
                TOTAL.addAndGet(stored);
                Log.L.info("Stored " + stored + " of " + batch.size() + " message(s) from " + queueName
                         + " (total this run: " + TOTAL.get() + ")");
            } catch (Exception e) {
                Db.rollbackQuietly(conn);
                try { if (qm != null) qm.backout(); } catch (Exception ignored) { }
                throw e;                                       // outer loop reconnects with back-off
            }
        }
    }

    /** One MQGET under syncpoint. Returns null when the queue is empty (after waiting if wait==true). */
    private MqMsg get(boolean wait, String qmName) throws Exception {
        MQMessage msg = new MQMessage();                       // fresh message => MsgId/CorrelId not used as selectors
        MQGetMessageOptions gmo = new MQGetMessageOptions();
        gmo.options = MQConstants.MQGMO_SYNCPOINT | MQConstants.MQGMO_FAIL_IF_QUIESCING
                    | (wait ? MQConstants.MQGMO_WAIT : MQConstants.MQGMO_NO_WAIT);
        gmo.waitInterval = wait ? waitMs : 0;
        try {
            queue.get(msg, gmo);
        } catch (MQException e) {
            if (e.reasonCode == MQConstants.MQRC_NO_MSG_AVAILABLE) return null;
            throw e;
        }
        return toMsg(qmName, queueName, msg);
    }

    /**
     * Optional poison-message protection: a message that has already been backed out
     * mq.backout.threshold times is moved to mq.backout.queue instead of being retried forever.
     * Disabled unless both settings are given.
     */
    private void divertPoison(List<MqMsg> batch) throws Exception {
        if (backoutQ == null) return;
        for (int i = batch.size() - 1; i >= 0; i--) {
            MqMsg m = batch.get(i);
            if (m.backoutCount >= backoutThreshold) {
                MQMessage out = new MQMessage();
                out.format = m.format;
                out.characterSet = m.ccsid;
                out.encoding = m.encoding;
                out.correlationId = m.msgId;
                out.write(m.raw);
                MQPutMessageOptions pmo = new MQPutMessageOptions();
                pmo.options = MQConstants.MQPMO_SYNCPOINT;
                backoutQ.put(out, pmo);
                Log.L.severe("Message " + RawStore.hex(m.msgId) + " backed out " + m.backoutCount
                           + " times - moved to " + backoutQueue);
                batch.remove(i);
            }
        }
    }

    // ---------------------------------------------------------------- browse mode (does not remove anything)
    /** Reads every message currently on the queue WITHOUT consuming it and stores it in T24_EVENT_RAW. */
    static int browseIntoRaw(Config cfg, Db db, String queueName) throws Exception {
        int max = cfg.getInt("browse.max", 1000);
        MQQueueManager qm = null;
        MQQueue q = null;
        Connection c = null;
        int seen = 0, stored = 0;
        try {
            qm = connect(cfg);
            q = qm.accessQueue(queueName, MQConstants.MQOO_BROWSE | MQConstants.MQOO_INQUIRE
                                        | MQConstants.MQOO_FAIL_IF_QUIESCING);
            Log.L.info("Browsing " + queueName + " (current depth " + q.getCurrentDepth() + ", reading at most " + max + ")");
            c = db.open();
            String qmName = cfg.require("mq.qmgr");
            boolean first = true;
            List<MqMsg> chunk = new ArrayList<>();
            while (seen < max) {
                MQMessage msg = new MQMessage();
                MQGetMessageOptions gmo = new MQGetMessageOptions();
                gmo.options = (first ? MQConstants.MQGMO_BROWSE_FIRST : MQConstants.MQGMO_BROWSE_NEXT)
                            | MQConstants.MQGMO_NO_WAIT | MQConstants.MQGMO_FAIL_IF_QUIESCING;
                first = false;
                try {
                    q.get(msg, gmo);
                } catch (MQException e) {
                    if (e.reasonCode == MQConstants.MQRC_NO_MSG_AVAILABLE) break;
                    throw e;
                }
                chunk.add(toMsg(qmName, queueName, msg));
                seen++;
                if (chunk.size() >= 100) { stored += RawStore.insert(c, chunk); c.commit(); chunk.clear(); }
            }
            if (!chunk.isEmpty()) { stored += RawStore.insert(c, chunk); c.commit(); }
            Log.L.info("Browse finished: " + seen + " message(s) read, " + stored + " new row(s) in T24_EVENT_RAW "
                     + "(messages were NOT removed from the queue)");
        } catch (Exception e) {
            Db.rollbackQuietly(c);
            throw e;
        } finally {
            closeQuietly(q); closeQuietly(qm); Db.closeQuietly(c);
        }
        return stored;
    }

    /** Prints queue depth etc. without touching any message. */
    static void checkQueue(Config cfg, String queueName) throws Exception {
        MQQueueManager qm = null;
        MQQueue q = null;
        try {
            qm = connect(cfg);
            q = qm.accessQueue(queueName, MQConstants.MQOO_INQUIRE | MQConstants.MQOO_FAIL_IF_QUIESCING);
            Log.L.info("MQ OK: queue manager " + qm.getName() + ", queue " + queueName + ", current depth = "
                     + q.getCurrentDepth() + ", max depth = " + q.getMaximumDepth()
                     + ", open input handles = " + q.getOpenInputCount());
        } finally {
            closeQuietly(q); closeQuietly(qm);
        }
    }

    static String describe(Throwable e) {
        if (e instanceof MQException) {
            MQException m = (MQException) e;
            return "MQ completion=" + m.completionCode + " reason=" + m.reasonCode + " (" + MQConstants.lookup(m.reasonCode, "MQRC_.*") + ")";
        }
        return e.toString();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
