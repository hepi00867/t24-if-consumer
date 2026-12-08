package t24if;

import java.io.PrintStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Routing step: after the processor has loaded an event into the typed tables, decide which job(s) it belongs to
 * and queue one T24_OUTBOX row per job, in the SAME transaction. An event is then loaded and queued, or neither.
 *
 * Driven by table T24_ROUTING (sql/30_routing_outbox.sql), one row per (queue, event type, job):
 *   - only ENABLED='Y' routes are used; the table is re-read every routing.refresh.seconds (no restart needed)
 *   - PARKED (not in the handover, docs/routing/decisions.md): ACTIVE_FROM, events received before it were not routed
 *   - FILTER_SQL: optional predicate on the event's main EV_ table row, e.g.  ACTION IN (1, 2, 3)
 *   - an event with no enabled route stays in the typed tables only; that is counted and logged
 * A route whose FILTER_SQL is invalid fails the messages it matches (raw row ERROR), so nothing is dropped silently:
 * fix the route, then reprocess (sql/20_monitoring.sql query 6). A route with an unknown EVENT_TYPE matches nothing;
 * it is logged as SEVERE when the routes are loaded and flagged by run.bat dbcheck and run.bat route-dryrun.
 * The unique key (ROUTE_ID, SOURCE_RAW_ID, SOURCE_EVT_SEQ) makes reprocess/reload harmless: an event that is
 * already in the outbox for a route is not queued again (the existing row is kept as it is).
 *
 * PAYLOAD (1 Dec, D14 + D19): built by the PayloadBuilder of the route's job (handover sections 8, 9.2, 9.3): the 9.3
 * envelope with "rows" named after the cards tables' columns, without job_id / outbox_id / sent_at / attempt, which the
 * adapter adds when it sends. A route whose job has no builder, or whose event is not the builder's, is unusable.
 * STATUS (handover 9.2, built 1 Dec): PENDING, or HELD / SKIPPED when the builder says so, with the reason in LAST_ERROR
 * (D17). A HELD row is logged as an ALERT. Events are decided and inserted one by one, so the D13 comparison of a later
 * event of the same message sees the row of an earlier one. The lifecycle per event: docs/event_cycle.md.
 * Data issues found by a builder (e.g. customer fields T24 does not send yet) do not stop the row: they are counted
 * in the log and printed by run.bat route-dryrun. Full flow: docs/full-flow.md.
 *
 * Not thread safe and bound to one connection: one instance per processor thread / connection.
 */
final class Router {

    static final class Route {
        final long id;
        final String queue, eventType, job, target, filterSql;
        // PARKED (ACTIVE_FROM, not in the handover): final Timestamp activeFrom;
        final boolean enabled;
        String mainTable;     // main EV_ table of the event type (null when the event type is unknown)
        String problem;       // why the route cannot be used, or null

        // PARKED (ACTIVE_FROM): the constructor took "Timestamp activeFrom" between filterSql and enabled
        Route(long id, String queue, String eventType, String job, String target, String filterSql, boolean enabled) {
            // trimmed: a stray blank typed into T24_ROUTING would otherwise make the route match nothing, silently
            this.id = id; this.queue = trim(queue); this.eventType = trim(eventType); this.job = trim(job); this.target = trim(target);
            this.filterSql = (filterSql == null || filterSql.trim().isEmpty()) ? null : filterSql.trim();
            this.enabled = enabled;
            // PARKED (ACTIVE_FROM): this.activeFrom = activeFrom;
        }

        private static String trim(String s) { return s == null ? null : s.trim(); }

        String label() { return "route " + id + " " + job + " (" + queue + " / " + eventType + ")"; }
    }

    /** What happens to one event on one route (route == null: the event matched no route). */
    static final class Decision {
        final Route route;
        final int evtSeq;
        final String eventName, eventId;
        String businessKey;   // T24_ID of the event; else the builder's key (PayloadBuilder.Payload.businessKey)
        String skip;          // why the event is NOT queued on this route, or null = queue it
        String status = PENDING;   // PENDING, HELD or SKIPPED, as the builder decided (handover 9.2)
        String reason;        // why HELD or SKIPPED: stored in LAST_ERROR (D17)
        String payload;       // JSON; built when the event is queued, and always in a dry-run (if the route is usable)
        int rowCount;         // rows in the payload ("row_count"): 1, or 2 for a card request carrying its customer
        final List<String> issues = new ArrayList<>();   // data problems found by the builder (column names only, no values)
        final List<String> notes = new ArrayList<>();    // how the payload was built (snapshot used, several values, ...)

        Decision(Route route, int evtSeq, String eventName, String eventId, String businessKey) {
            this.route = route; this.evtSeq = evtSeq; this.eventName = eventName; this.eventId = eventId; this.businessKey = businessKey;
        }
    }

    // package-private: RouterTest checks that every column used here is declared in sql/30_routing_outbox.sql
    static final String LOAD =
        "SELECT ROUTE_ID, QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL, ENABLED "
      + "FROM T24_ROUTING ORDER BY ROUTE_ID";
    // PARKED (ACTIVE_FROM): "SELECT ROUTE_ID, QUEUE_NAME, EVENT_TYPE, JOB_NAME, TARGET_NAME, FILTER_SQL, ACTIVE_FROM, ENABLED "
    static final String INSERT =
        "INSERT INTO T24_OUTBOX (ROUTE_ID, JOB_NAME, EVENT_NAME, SOURCE_RAW_ID, SOURCE_EVT_SEQ, SOURCE_EVENT_ID, "
      + "BUSINESS_KEY, PAYLOAD, STATUS, LAST_ERROR) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    /** The outbox row of one event on one route, read back by route-dryrun save. */
    static final String READ_BACK =
        "SELECT OUTBOX_ID, STATUS, CREATED_AT FROM T24_OUTBOX WHERE ROUTE_ID = ? AND SOURCE_RAW_ID = ? AND SOURCE_EVT_SEQ = ?";
    /** The statuses routing writes (handover 9.2). Bound on the insert, never left to the column default. */
    static final String PENDING = "PENDING";
    /** Waiting for missing data: a card request without the customer data card creation needs (handover 9.2). */
    static final String HELD = "HELD";
    /** Nothing to send: a customer event whose content equals the last row queued for the CIF (handover 9.2, D13). */
    static final String SKIPPED = "SKIPPED";
    /** The unique key that makes a reprocess harmless (sql/30_routing_outbox.sql). */
    static final String OUTBOX_SOURCE_KEY = "UQ_T24_OUTBOX_SOURCE";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");

    private final Mapping mapping;
    private final long refreshMs;
    private long lastLoad = 0;
    private String lastSummary = "";
    private List<Route> routes = new ArrayList<>();
    private final Map<Long, PreparedStatement> filterStmts = new HashMap<>();
    private PreparedStatement insert;
    private final Map<String, Integer> unrouted = new TreeMap<>();   // "queue / event" -> count since the last report
    private final Map<String, Integer> issueCounts = new TreeMap<>(); // "job: issue" -> count since the last report
    private final Map<String, Integer> filtered = new TreeMap<>();    // "route: reason" -> events not queued, since the last report
    private final Map<String, Integer> statuses = new TreeMap<>();    // "job STATUS" -> rows queued, since the last report
    /** The payload builder per JOB_NAME (D14). Package-private: a test may add a builder before load(). */
    final Map<String, PayloadBuilder> builders = PayloadBuilder.handoverJobs();

    Router(Config cfg, Mapping mapping) {
        this.mapping = mapping;
        this.refreshMs = Math.max(5, cfg.getInt("routing.refresh.seconds", 60)) * 1000L;
    }

    // ------------------------------------------------------------------------------------------ loading
    /** (Re)reads T24_ROUTING and checks every route against the mapping and the database. */
    void load(Connection c) throws SQLException {
        List<Route> list = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(LOAD); ResultSet rs = ps.executeQuery()) {
            while (rs.next())
                list.add(new Route(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                                   rs.getString(6), "Y".equals(rs.getString(7))));
                // PARKED (ACTIVE_FROM): rs.getString(6), rs.getTimestamp(7), "Y".equals(rs.getString(8))));
            try (PreparedStatement ob = c.prepareStatement("SELECT COUNT(*) FROM T24_OUTBOX WHERE 1 = 0");
                 ResultSet x = ob.executeQuery()) { x.next(); }
        } catch (SQLException e) {
            if (e.getErrorCode() != 942) throw e;   // ORA-00942 table or view does not exist
            throw new SQLException("Routing tables missing: run sql/30_routing_outbox.sql as T24_IF, or set routing.enabled=false. "
                    + e.getMessage(), e.getSQLState(), e.getErrorCode(), e);
        }
        for (Route r : list) {
            checkRoute(r);
            if (r.problem == null && r.filterSql != null) checkFilter(c, r);
        }
        install(list);
    }

    /** Re-reads the routes every routing.refresh.seconds, logs changes and the events that were not routed. */
    void refreshIfDue(Connection c) throws SQLException {
        if (System.currentTimeMillis() - lastLoad < refreshMs) return;
        if (!unrouted.isEmpty()) {
            Log.L.info("Not routed since the last report (no enabled route, stored in typed tables only): " + unrouted);
            unrouted.clear();
        }
        if (!filtered.isEmpty()) {   // handover 9.1 "Log it, so nothing disappears unnoticed"
            Log.L.info("Not queued since the last report (route matched, FILTER_SQL not met; stored in typed tables only): " + filtered);
            filtered.clear();
        }
        if (!statuses.isEmpty()) {
            Log.L.info("Queued in T24_OUTBOX since the last report: " + statuses);
            statuses.clear();
        }
        if (!issueCounts.isEmpty()) {
            Log.L.warning("Queued with data issues since the last report (run.bat route-dryrun shows them per event): " + issueCounts);
            issueCounts.clear();
        }
        load(c);
        String summary = describe(false);
        if (!summary.equals(lastSummary)) {
            Log.L.info("Routing table loaded: " + summary);
            for (Route r : routes)
                if (r.enabled && r.problem != null)
                    Log.L.severe(r.label() + " cannot be used: " + r.problem + " -> the events it matches go to ERROR until it is fixed");
            lastSummary = summary;
        }
    }

    /** Offline use (selftest): routes are checked against the mapping only, FILTER_SQL must be null. */
    static Router offline(Mapping mapping, List<Route> list) {
        Router r = new Router(Config.empty(), mapping);
        for (Route rt : list) r.checkRoute(rt);
        r.install(list);
        return r;
    }

    private void install(List<Route> list) {
        closeFilters();
        routes = list;
        lastLoad = System.currentTimeMillis();
    }

    /** The event type must be known, and the job must have a payload builder that reads that event (D14). */
    private void checkRoute(Route r) {
        Mapping.Event ev = mapping.byName.get(r.eventType);
        if (ev == null) {
            String hint = mapping.byBatchRoot.containsKey(r.eventType) ? " (use the event name, not the Batch wrapper)" : "";
            r.problem = "unknown EVENT_TYPE '" + r.eventType + "'" + hint + "; known: " + mapping.byName.keySet();
            return;
        }
        r.mainTable = ev.main.name;
        PayloadBuilder b = builders.get(r.job);
        if (b == null)
            r.problem = "no payload builder for JOB_NAME '" + r.job + "' (D14; known jobs: " + builders.keySet() + ")";
        else if (!b.eventNames().contains(r.eventType))
            r.problem = "job " + r.job + " builds its payload from " + String.join(" / ", b.eventNames())
                    + " events (handover section 8), not from " + r.eventType;
    }

    private void checkFilter(Connection c, Route r) {
        // 1 = 0: Oracle still parses the predicate and checks the column names, but reads nothing
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM " + r.mainTable + " WHERE 1 = 0 AND (" + r.filterSql + ")");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
        } catch (SQLException e) {
            r.problem = "invalid FILTER_SQL [" + r.filterSql + "] on " + r.mainTable + ": " + firstLine(e.getMessage());
        }
    }

    /** The routes as last loaded, in ROUTE_ID order (read-only). */
    List<Route> routes() { return java.util.Collections.unmodifiableList(routes); }

    String describe(boolean all) {
        int en = 0;
        for (Route r : routes) if (r.enabled) en++;
        StringBuilder sb = new StringBuilder().append(routes.size()).append(" route(s), ").append(en).append(" enabled");
        for (Route r : routes) {
            if (!all && !r.enabled) continue;
            sb.append("\n  ").append(r.enabled ? "[ON ] " : "[off] ").append(r.label()).append(" -> ").append(r.target);
            if (r.filterSql != null) sb.append(" filter [").append(r.filterSql).append(']');
            if (r.problem != null) sb.append("  ** UNUSABLE: ").append(r.problem);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------------------------------ routing
    /**
     * Queues the events of one raw message on their enabled routes. Must run in the processor's transaction,
     * AFTER the typed rows were inserted (FILTER_SQL reads them). Returns the number of outbox rows inserted.
     */
    int route(Connection c, long rawId, String queue, Timestamp receivedAt, EventMapper.Result res) throws SQLException {
        int queued = 0;
        // event by event: decide, then insert, so a later event of the same message sees the rows of the earlier ones (D13)
        for (int seq = 1; seq <= res.eventNames.size(); seq++) {
            for (Decision d : decideEvent(c, rawId, queue, receivedAt, res, seq, true, false)) {
                if (d.route == null) {
                    unrouted.merge(queue + " / " + d.eventName, 1, Integer::sum);
                    Log.L.fine("Raw " + rawId + " evt " + d.evtSeq + " " + d.eventName + ": " + d.skip);
                } else if (d.skip != null) {
                    filtered.merge(d.route.label() + ": " + d.skip, 1, Integer::sum);
                    Log.L.fine("Raw " + rawId + " evt " + d.evtSeq + " not queued on " + d.route.label() + ": " + d.skip);
                } else if (insert(c, rawId, d)) {
                    queued++;
                    statuses.merge(d.route.job + " " + d.status, 1, Integer::sum);
                    Log.L.fine("Raw " + rawId + " evt " + d.evtSeq + " queued as " + d.status + " on " + d.route.label()
                            + (d.reason == null ? "" : ": " + d.reason)
                            + (d.issues.isEmpty() ? "" : "; data issues: " + String.join("; ", d.issues)));
                    for (String i : d.issues) issueCounts.merge(d.route.job + ": " + i, 1, Integer::sum);
                    // handover 9.2: "keep the row HELD and raise an alert". Who receives alerts and how = A15; until then
                    // the log line below and sql/20 query 15. The reason names columns only, no personal data.
                    if (HELD.equals(d.status))
                        Log.L.warning("ALERT: raw " + rawId + " evt " + d.evtSeq + " queued as HELD on " + d.route.label()
                                + ": " + d.reason + ". sql/20 query 15 lists HELD rows; release by hand: V45");
                }
            }
        }
        return queued;
    }

    /**
     * The routing decision for every event of a message.
     * dryRun=false (processor): enabled routes only; a matching unusable route throws, so the message goes to ERROR.
     * dryRun=true: disabled routes too, every reason is reported, the payload is always built, nothing throws.
     * typedRowsPresent=false: the typed rows are not in the database, so FILTER_SQL cannot be evaluated.
     */
    List<Decision> decide(Connection c, long rawId, String queue, Timestamp receivedAt, EventMapper.Result res,
                          boolean typedRowsPresent, boolean dryRun) throws SQLException {
        List<Decision> out = new ArrayList<>();
        for (int seq = 1; seq <= res.eventNames.size(); seq++)
            out.addAll(decideEvent(c, rawId, queue, receivedAt, res, seq, typedRowsPresent, dryRun));
        return out;
    }

    /** The routing decision for one event (EVT_SEQ) of a message; see decide(). */
    List<Decision> decideEvent(Connection c, long rawId, String queue, Timestamp receivedAt, EventMapper.Result res, int seq,
                               boolean typedRowsPresent, boolean dryRun) throws SQLException {
        List<Decision> out = new ArrayList<>();
        String ev = res.eventNames.get(seq - 1);
        Mapping.Table main = mapping.byName.get(ev).main;
        Object[] mainValues = mainRow(res, seq);
        String key = text(value(main, mainValues, "T24_ID"));
        String eventId = text(value(main, mainValues, "EC_EVENT_ID"));
        boolean matched = false;
        for (Route r : routes) {
            if (!r.eventType.equals(ev) || !r.queue.equals(queue) || (!r.enabled && !dryRun)) continue;
            matched = true;
            Decision d = new Decision(r, seq, ev, eventId, key);
            List<String> why = new ArrayList<>();
            if (r.problem != null) {
                if (!dryRun) throw new IllegalStateException(r.label() + " cannot be used: " + r.problem
                        + ". Fix T24_ROUTING, then reprocess this message (sql/20_monitoring.sql query 6)");
                why.add("route unusable: " + r.problem);
            } else {
                if (!r.enabled) why.add("route disabled (ENABLED='N')");
                // PARKED (ACTIVE_FROM, not in the handover): receivedAt is unused while this is parked
                // if (receivedAt != null && r.activeFrom != null && receivedAt.before(r.activeFrom))
                //     why.add("received " + receivedAt + " before ACTIVE_FROM " + r.activeFrom);
                if (r.filterSql != null && (why.isEmpty() || dryRun)) {
                    if (!typedRowsPresent) why.add("FILTER_SQL not evaluated (raw row not PROCESSED, typed rows not loaded)");
                    else if (!filterMatches(c, r, rawId, seq)) why.add("FILTER_SQL not matched [" + r.filterSql + "]");
                }
            }
            d.skip = why.isEmpty() ? null : String.join("; ", why);
            if (r.problem == null && (d.skip == null || dryRun)) build(c, d, rawId, seq, ev, res, dryRun);
            out.add(d);
        }
        if (!matched) {
            Decision d = new Decision(null, seq, ev, eventId, key);
            d.skip = (dryRun ? "no route in T24_ROUTING" : "no enabled route") + " for queue " + queue + " / event " + ev;
            out.add(d);
        }
        return out;
    }

    /**
     * Builds the payload with the builder of the route's job (D14). c is the processor's connection (look-ups such as the
     * newest customer snapshot read in the same transaction) or null offline. In a dry-run a database error is reported.
     */
    private void build(Connection c, Decision d, long rawId, int seq, String eventName, EventMapper.Result res, boolean dryRun)
            throws SQLException {
        PayloadBuilder.EventRows event = PayloadBuilder.EventRows.of(mapping.byName.get(eventName), rawId, seq, res);
        try {
            PayloadBuilder.Payload p = builders.get(d.route.job).build(new PayloadBuilder.Input(c, mapping, event));
            d.payload = p.json;
            if (d.businessKey == null) d.businessKey = p.businessKey;   // an event without T24_ID: the builder's key (D28)
            d.rowCount = p.rows.size();
            d.status = p.status;
            d.reason = p.reason;
            d.issues.addAll(p.issues);
            d.notes.addAll(p.notes);
        } catch (SQLException e) {
            if (!dryRun) throw new SQLException(d.route.label() + ": payload look-up failed: " + e.getMessage(),
                    e.getSQLState(), e.getErrorCode(), e);
            d.issues.add("payload not built, database error: " + firstLine(e.getMessage()));
        }
    }

    private boolean filterMatches(Connection c, Route r, long rawId, int evtSeq) throws SQLException {
        PreparedStatement ps = filterStmts.get(r.id);
        if (ps == null) {
            ps = c.prepareStatement("SELECT COUNT(*) FROM " + r.mainTable + " WHERE RAW_ID = ? AND EVT_SEQ = ? AND (" + r.filterSql + ")");
            filterStmts.put(r.id, ps);
        }
        ps.setLong(1, rawId);
        ps.setInt(2, evtSeq);
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1) > 0;
        } catch (SQLException e) {   // e.g. ORA-01722 when the filter compares a text column with a number
            throw new SQLException(r.label() + ": FILTER_SQL [" + r.filterSql + "] failed: " + e.getMessage(),
                    e.getSQLState(), e.getErrorCode(), e);
        }
    }

    /** Inserts the outbox row with the decided status. Returns false when the event is already queued on this route (reprocess / reload). */
    boolean insert(Connection c, long rawId, Decision d) throws SQLException {
        if (insert == null) insert = c.prepareStatement(INSERT);
        insert.setLong(1, d.route.id);
        insert.setString(2, d.route.job);
        insert.setString(3, d.eventName);
        insert.setLong(4, rawId);
        insert.setInt(5, d.evtSeq);
        setText(insert, 6, d.eventId);
        setText(insert, 7, d.businessKey);
        insert.setCharacterStream(8, new StringReader(d.payload), d.payload.length());
        insert.setString(9, d.status);                                     // PENDING, HELD or SKIPPED (handover 9.2)
        setText(insert, 10, d.reason == null || d.reason.length() <= 4000 ? d.reason : d.reason.substring(0, 4000));   // D17
        try {
            insert.executeUpdate();
            return true;
        } catch (SQLException e) {
            // Only the handover's duplicate-routing key (§9.2: route, raw id, event sequence) means "already queued".
            // Any other ORA-00001 (e.g. on the primary key) is a real problem: passed on, so the message goes to ERROR.
            if (e.getErrorCode() != 1 || e.getMessage() == null || !e.getMessage().contains(OUTBOX_SOURCE_KEY)) throw e;
            Log.L.fine("Raw " + rawId + " evt " + d.evtSeq + " already in T24_OUTBOX for " + d.route.label() + ": kept as is");
            return false;
        }
    }

    // ------------------------------------------------------------------------------------------ payload
    // PARKED 1 Dec (replaced by the per-job PayloadBuilder, D14). The generic event JSON (header, "event" = every main
    // column, "lists" = every child table) is outside the handover's contract: 9.3 "Rows use the column names of the
    // cards tables". Kept for reference only; nothing calls it. Restore = remove the "// " prefix.
    // /** The event as JSON: header, "event" (main row) and "lists" (one array per child table). All values are text. */
    // static String payload(Route r, long rawId, String queue, int evtSeq, String eventName, EventMapper.Result res, Mapping mapping) {
    //     Mapping.Event ev = mapping.byName.get(eventName);
    //     Object[] main = mainRow(res, evtSeq);
    //     Json j = Json.create().beginObject()
    //             // PARKED (D15, not in the handover; docs/routing/decisions.md): .name("payload_version").value(1)
    //             .name("job_name").value(r.job)
    //             .name("route_id").value(r.id)
    //             .name("event_name").value(eventName)
    //             .name("source_queue").value(queue)
    //             .name("source_raw_id").value(rawId)
    //             .name("source_evt_seq").value(evtSeq)
    //             .name("source_event_id").value(text(value(ev.main, main, "EC_EVENT_ID")))
    //             .name("business_key").value(text(value(ev.main, main, "T24_ID")))
    //             .name("event");
    //     columns(j, ev.main, main);
    //     j.name("lists").beginObject();
    //     for (Mapping.Table t : ev.all) {
    //         if (t.main) continue;
    //         j.name(listName(ev.main, t)).beginArray();
    //         for (EventMapper.Row row : res.rows)
    //             if (row.evtSeq == evtSeq && row.table == t) columns(j, t, row.values);
    //         j.endArray();
    //     }
    //     return j.endObject().endObject().toString();
    // }
    //
    // private static void columns(Json j, Mapping.Table t, Object[] values) {
    //     j.beginObject();
    //     for (int i = 0; i < t.cols.size(); i++) j.name(t.cols.get(i).name).value(text(values == null ? null : values[i]));
    //     j.endObject();
    // }
    //
    // private static String listName(Mapping.Table main, Mapping.Table child) {
    //     String p = main.name + "_";
    //     return child.name.startsWith(p) ? child.name.substring(p.length()) : child.name;
    // }

    private static Object[] mainRow(EventMapper.Result res, int evtSeq) {
        for (EventMapper.Row row : res.rows) if (row.evtSeq == evtSeq && row.table.main) return row.values;
        return null;
    }

    private static Object value(Mapping.Table t, Object[] values, String col) {
        if (values == null) return null;
        for (int i = 0; i < t.cols.size(); i++) if (t.cols.get(i).name.equals(col)) return values[i];
        return null;
    }

    /** Typed value -> text: numbers without exponent, dates yyyy-mm-dd, timestamps yyyy-mm-ddThh:mi:ss.fff. */
    static String text(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal) return ((BigDecimal) v).toPlainString();
        if (v instanceof Timestamp) return ((Timestamp) v).toLocalDateTime().format(TS);
        return v.toString();   // String, java.sql.Date (yyyy-mm-dd), Integer
    }

    private static void setText(PreparedStatement ps, int i, String v) throws SQLException {
        if (v == null) ps.setNull(i, Types.VARCHAR); else ps.setString(i, v);
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        return (nl < 0 ? s : s.substring(0, nl)).trim();
    }

    private void closeFilters() {
        for (PreparedStatement ps : filterStmts.values()) try { ps.close(); } catch (Exception ignored) { }
        filterStmts.clear();
    }

    void close() {
        closeFilters();
        if (insert != null) try { insert.close(); } catch (Exception ignored) { }
        insert = null;
    }

    // ------------------------------------------------------------------------------------------ commands
    // PARKED (D15, not in the handover; docs/routing/decisions.md). run.bat dbcheck and run.bat route-dryrun print
    // and check the same route list. Restore: remove the "// " in front of the lines below and the Main case "routes".
    // /** run.bat routes : list the routes and check them. Read-only. */
    // static void printRoutes(Config cfg, Mapping mapping) throws Exception {
    //     Router r = new Router(cfg, mapping);
    //     try (Connection c = new Db(cfg).open()) {
    //         r.load(c);
    //         System.out.println("routing.enabled=" + cfg.getBool("routing.enabled", false) + ", " + r.describe(true));
    //     } finally {
    //         r.close();
    //     }
    // }

    /**
     * run.bat route-dryrun [save] [last N | id id ...] : what routing does with stored raw messages, on every route
     * (disabled ones too). Each payload is printed as indented JSON, with its data issues and notes, to the console only
     * (payloads hold personal data). Handover 9.7 step 2: "a dry-run mode that prints the payloads".
     *
     * Without "save": read-only, nothing is written.
     * With "save" (user request 1 Dec; D22 in docs/decision_pending.md): the rows the processor WOULD queue (enabled
     * route, FILTER_SQL matched, raw row PROCESSED) are inserted into T24_OUTBOX with the status the processor would
     * give them (PENDING, HELD or SKIPPED), committed per raw message and read back. route-dryrun itself sends nothing,
     * but a running adapter (adapter.enabled=true) sends the PENDING rows to the route's listener. An event already in the outbox for a route
     * is kept as it is (unique key UQ_T24_OUTBOX_SOURCE), so save can be repeated.
     */
    static void dryRun(Config cfg, Mapping mapping, String[] args) throws Exception {
        int a = 1;
        boolean save = args.length > a && args[a].equalsIgnoreCase("save");
        if (save) a++;
        List<Long> ids = new ArrayList<>();
        int last = 10;
        if (args.length > a && args[a].equalsIgnoreCase("last")) { if (args.length > a + 1) last = Integer.parseInt(args[a + 1]); }
        else for (int i = a; i < args.length; i++) ids.add(Long.parseLong(args[i]));

        String cols = "SELECT RAW_ID, QUEUE_NAME, RECEIVED_AT, STATUS, PAYLOAD FROM T24_EVENT_RAW ";
        EventMapper mapper = new EventMapper(mapping);
        Router r = new Router(cfg, mapping);
        PrintStream out = System.out;
        try (Connection c = new Db(cfg).open()) {
            r.load(c);
            out.println("Routes: " + r.describe(true));
            out.println(save ? "Mode: SAVE - rows that would be queued are inserted into T24_OUTBOX with their status. route-dryrun sends"
                               + " nothing; a running adapter (adapter.enabled=true) sends the PENDING rows to the route's listener"
                             : "Mode: read-only - nothing is written (add \"save\" to insert the rows). Without save, a SKIPPED decision"
                               + " cannot see the rows of earlier events of the same message");
            out.println("Payload = the 9.3 envelope without job_id, outbox_id, sent_at, attempt (the adapter adds them when it sends; D19)");
            List<Object[]> raws = new ArrayList<>();
            if (ids.isEmpty()) {
                try (PreparedStatement ps = c.prepareStatement(cols + "ORDER BY RAW_ID DESC FETCH FIRST ? ROWS ONLY")) {
                    ps.setInt(1, last);
                    try (ResultSet rs = ps.executeQuery()) { while (rs.next()) raws.add(rawRow(rs)); }
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement(cols + "WHERE RAW_ID = ?")) {
                    for (long id : ids) {
                        ps.setLong(1, id);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) raws.add(rawRow(rs));
                            else out.println("== raw " + id + ": not found");
                        }
                    }
                }
            }
            for (Object[] raw : raws)
                dryRunOne(c, r, mapper, (Long) raw[0], (String) raw[1], (Timestamp) raw[2], (String) raw[3], (String) raw[4], save, out);
            c.rollback();   // read-only mode wrote nothing; save mode committed per message already
        } finally {
            r.close();
        }
    }

    private static Object[] rawRow(ResultSet rs) throws SQLException {
        return new Object[]{rs.getLong(1), rs.getString(2), rs.getTimestamp(3), rs.getString(4), rs.getString(5)};
    }

    /** One raw message of route-dryrun: the decisions and payloads, and with save the rows inserted. Package-private for tests. */
    static void dryRunOne(Connection c, Router r, EventMapper mapper, long rawId, String queue, Timestamp received,
                          String status, String xml, boolean save, PrintStream out) throws SQLException {
        out.println();
        out.println("== raw " + rawId + "  queue " + queue + "  received " + received + "  status " + status);
        EventMapper.Result res;
        try {
            res = mapper.map(rawId, xml == null ? "" : xml);
        } catch (EventMapper.MappingException e) {
            out.println("   cannot be mapped (the processor would mark it ERROR): " + e.getMessage());
            return;
        }
        boolean processed = "PROCESSED".equals(status);
        boolean saving = save && processed;
        int saved = 0;
        try {
            // event by event, like the processor: with save, a later event of the message sees the rows of earlier ones (D13)
            for (int seq = 1; seq <= res.eventNames.size(); seq++) {
                for (Decision d : r.decideEvent(c, rawId, queue, received, res, seq, processed, true)) {
                    String head = "   evt " + d.evtSeq + " " + d.eventName + " key=" + d.businessKey;
                    if (d.route == null) { out.println(head + ": NOT ROUTED - " + d.skip); continue; }
                    out.println(head + " -> " + d.route.label() + ": "
                            + (d.skip == null ? "WOULD BE QUEUED as " + d.status : "would NOT be queued - " + d.skip));
                    if (d.reason != null) out.println("      reason: " + d.reason);
                    for (String n : d.notes) out.println("      note:  " + n);
                    for (String i : d.issues) out.println("      issue: " + i);
                    if (d.payload != null) out.println("      " + Json.pretty(d.payload).replace("\n", "\n      "));
                    if (!saving || d.skip != null || d.payload == null) continue;
                    boolean inserted = r.insert(c, rawId, d);
                    saved++;
                    try (PreparedStatement ps = c.prepareStatement(READ_BACK)) {
                        ps.setLong(1, d.route.id);
                        ps.setLong(2, rawId);
                        ps.setInt(3, d.evtSeq);
                        try (ResultSet rs = ps.executeQuery()) {
                            String row = rs.next() ? "OUTBOX_ID=" + rs.getLong(1) + " STATUS=" + rs.getString(2) + " CREATED_AT=" + rs.getTimestamp(3)
                                                   : "not found after the insert";
                            out.println("   save: evt " + d.evtSeq + " " + d.route.job + " -> "
                                    + (inserted ? "inserted: " : "already in T24_OUTBOX, kept as it is: ") + row);
                        }
                    }
                }
            }
            if (saving) {
                c.commit();
                if (saved == 0) out.println("   save: nothing to save (no event would be queued; see the reasons above)");
            }
        } catch (SQLException e) {
            if (!saving) throw e;
            Db.rollbackQuietly(c);
            out.println("   save FAILED, rolled back: " + e.getMessage());
        }
        if (save && !processed)
            out.println("   save: nothing saved, the raw row is " + status + " (the typed rows must be loaded first: run.bat process)");
    }

    /**
     * run.bat parse : offline payload preview. Each event is built by the handover job that reads it (handover 9.1 routes),
     * without the routing table or the database, so no FILTER_SQL and no customer look-up.
     */
    static void preview(Mapping mapping, EventMapper.Result res, long rawId, PrintStream out) {
        Map<String, PayloadBuilder> jobs = PayloadBuilder.handoverJobs();
        for (int seq = 1; seq <= res.eventNames.size(); seq++) {
            String ev = res.eventNames.get(seq - 1);
            boolean any = false;
            for (PayloadBuilder b : jobs.values()) {
                if (!b.eventNames().contains(ev)) continue;
                any = true;
                try {
                    PayloadBuilder.Payload p = b.build(new PayloadBuilder.Input(null, mapping,
                            PayloadBuilder.EventRows.of(mapping.byName.get(ev), rawId, seq, res)));
                    out.println("-- payload preview, evt " + seq + " " + ev + " -> job " + b.job() + ", status " + p.status
                            + " (offline: no FILTER_SQL, no look-ups)");
                    if (p.reason != null) out.println("   reason: " + p.reason);
                    for (String n : p.notes) out.println("   note:  " + n);
                    for (String i : p.issues) out.println("   issue: " + i);
                    out.println("   " + Json.pretty(p.json).replace("\n", "\n   "));
                } catch (SQLException e) {   // cannot happen offline (no connection), kept for the compiler
                    out.println("-- payload preview, evt " + seq + ": " + e.getMessage());
                }
            }
            if (!any) out.println("-- evt " + seq + " " + ev + ": no handover job reads this event (no route, handover 9.1)");
        }
    }
}
