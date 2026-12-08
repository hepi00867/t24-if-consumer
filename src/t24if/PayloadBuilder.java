package t24if;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Builds the T24_OUTBOX.PAYLOAD of one event for one job: the job-specific JSON of handover sections 8, 9.2 and 9.3.
 * Decision D14 (docs/routing/decisions.md): Router stays; one builder per job, chosen by T24_ROUTING.JOB_NAME.
 * A route whose job has no builder, or whose EVENT_TYPE is not the event the builder reads, is unusable (checked at load).
 *
 * PAYLOAD = the section 9.3 envelope WITHOUT the four fields that are only known when the adapter sends
 * (job_id, outbox_id, sent_at, attempt). Decision D19 in docs/decision_pending.md:
 *   {"job_name":"..","event_name":"..","source_raw_id":n,"row_count":n,"rows":[{"CARDS_COLUMN":"text", ...}]}
 * - Rows use the column names of the cards tables (§9.3, §8.1 to §8.3). Every value is text or null, as in the §9.3 example.
 * - Never sent: ID, CREATED_DATE, PROCESS_STATUS (filled on the cards side, §8), JCC_*, PROCESSED_DATE, JCC_EXISTS_CHECK,
 *   JCC_LAST_ACTION (written by the processors, §8.1). JOB_ID is the adapter's (§8.1, §8.3 "Adapter"; format = D9).
 * - Data problems (a missing key column, an amount that is not a number, customer data T24 does not publish yet) do not
 *   stop the row. They come back as "issues", which run.bat route-dryrun prints and the processor counts in its log.
 *   Issue texts name columns only, never values: payloads hold personal data, the log must not (§9.5 point 5).
 *
 * Outbox status (handover 9.2, built 1 Dec on your go-ahead; lifecycle in docs/event_cycle.md):
 *   - PENDING: ready to send (default).
 *   - HELD:    a repayment in a currency other than EUR (§8.3, D27); a JCCCardAccounting event without one clear
 *              repayment entry, or a reversal (D28). A card request is NOT held since 7 Dec (D29): no CIF, no customer
 *              event or missing customer data -> PENDING, the would-be HELD reason in LAST_ERROR.
 *              The reason goes to LAST_ERROR (D17); Router logs the alert.
 *   - SKIPPED: a customer event whose business content equals the latest earlier non-SKIPPED row of the CIF (D13).
 * Still open (docs/decision_pending.md): D4 (customer row without name / surname: today PENDING with an issue), D6
 * (automatic release of a HELD row; today by hand: V45), D23 (other data problems: today PENDING with an issue).
 */
interface PayloadBuilder {

    /** The T24_ROUTING.JOB_NAME this builder serves. */
    String job();

    /** The event it reads (§8); for a job fed by several events, the first (handover) one. */
    String eventName();

    /**
     * Every event this job builds its payload from. A route of this job on another EVENT_TYPE is unusable. One job, one
     * listener, one cards table: CARD_REPAYMENT reads JCCFTCardUpdate (§8.3) and JCCCardAccounting (D28, 3 Dec), two ways
     * a credit card is repaid, both into T24_CARD_REPAYMENTS.
     */
    default List<String> eventNames() { return List.of(eventName()); }

    /** Builds the payload of one event. Throws only on a database error (the processor then marks the message ERROR). */
    Payload build(Input in) throws SQLException;

    /** The builders of the four handover jobs (§9.1), by JOB_NAME. A new job with a new payload shape = a new builder. */
    static Map<String, PayloadBuilder> handoverJobs() {
        Map<String, PayloadBuilder> m = new LinkedHashMap<>();
        for (PayloadBuilder b : List.of(new CustomerUpdate(), new CardRequest(), new CardChange(), new CardRepayment()))
            m.put(b.job(), b);
        return m;
    }

    /** The event whose snapshots give the customer rows (§8.1). */
    String CUSTOMER_EVENT = "JCCCustCardUpdate";

    // ============================================================================================ input and output

    /** What a builder gets: the event being routed and, for look-ups, the processor's connection. */
    final class Input {
        final Connection c;        // same connection and transaction as the typed rows; null offline (selftest, parse)
        final Mapping mapping;
        final EventRows event;     // the event being routed, as parsed from the message

        Input(Connection c, Mapping mapping, EventRows event) { this.c = c; this.mapping = mapping; this.event = event; }
    }

    /** A built payload: the JSON to store, its rows as column -> value, the data issues and how it was built. */
    final class Payload {
        final String json;
        final List<Map<String, String>> rows;
        final List<String> issues;
        final List<String> notes;
        String status = Router.PENDING;   // PENDING, HELD or SKIPPED (handover 9.2)
        String reason;                    // why HELD or SKIPPED; stored in LAST_ERROR (D17). Column names only, no values
        /**
         * T24_OUTBOX.BUSINESS_KEY when the event has no T24_ID (Router uses T24_ID first). The adapter keeps the rows of
         * one JOB_NAME + BUSINESS_KEY in order (§9.3). JCCCardAccounting: REF_NO, the same key as a JCCFTCardUpdate repayment.
         */
        String businessKey;

        private Payload(String json, List<Map<String, String>> rows, List<String> issues, List<String> notes) {
            this.json = json; this.rows = rows; this.issues = issues; this.notes = notes;
        }

        static Payload of(String job, String event, long rawId, List<Map<String, String>> rows, List<String> issues, List<String> notes) {
            return new Payload(envelope(job, event, rawId, rows), rows, issues, notes);
        }

        Payload status(String status, String reason) { this.status = status; this.reason = reason; return this; }

        Payload businessKey(String key) { this.businessKey = key; return this; }
    }

    /** The stored part of the §9.3 envelope. The adapter adds job_id, outbox_id, sent_at and attempt when it sends (D19). */
    static String envelope(String job, String event, long rawId, List<Map<String, String>> rows) {
        Json j = Json.create().beginObject()
                .name("job_name").value(job)
                .name("event_name").value(event)
                .name("source_raw_id").value(rawId)
                .name("row_count").value(rows.size())
                .name("rows").beginArray();
        for (Map<String, String> row : rows) {
            j.beginObject();
            for (Map.Entry<String, String> e : row.entrySet()) j.name(e.getKey()).value(e.getValue());
            j.endObject();
        }
        return j.endArray().endObject().toString();
    }

    // ============================================================================================ the typed rows of one event

    /** The typed rows of one event (main row and child rows), from the parsed message or read back from the database. */
    final class EventRows {
        final Mapping.Event ev;
        final long rawId;
        final int evtSeq;
        final Object[] main;                                                  // values in mapping order; null = no main row
        private final Map<String, List<Object[]>> children = new LinkedHashMap<>();   // child table -> rows in SEQ order

        private EventRows(Mapping.Event ev, long rawId, int evtSeq, Object[] main) {
            this.ev = ev; this.rawId = rawId; this.evtSeq = evtSeq; this.main = main;
        }

        /** From the parsed message: the rows the processor has just inserted (or would insert). */
        static EventRows of(Mapping.Event ev, long rawId, int evtSeq, EventMapper.Result res) {
            Object[] main = null;
            List<EventMapper.Row> kids = new ArrayList<>();
            for (EventMapper.Row r : res.rows) {
                if (r.evtSeq != evtSeq) continue;
                if (r.table.main) main = r.values; else kids.add(r);
            }
            kids.sort(Comparator.comparingInt(r -> r.seq));
            EventRows e = new EventRows(ev, rawId, evtSeq, main);
            for (EventMapper.Row r : kids) e.children.computeIfAbsent(r.table.name, k -> new ArrayList<>()).add(r.values);
            return e;
        }

        /** Read back from the typed tables (D12: an older or newer snapshot of a CIF). Null when the event is not there. */
        static EventRows load(Connection c, Mapping.Event ev, long rawId, int evtSeq) throws SQLException {
            List<Object[]> main = select(c, ev.main, rawId, evtSeq);
            if (main.isEmpty()) return null;
            EventRows e = new EventRows(ev, rawId, evtSeq, main.get(0));
            for (Mapping.Table t : ev.all) if (!t.main) e.children.put(t.name, select(c, t, rawId, evtSeq));
            return e;
        }

        private static List<Object[]> select(Connection c, Mapping.Table t, long rawId, int evtSeq) throws SQLException {
            StringBuilder cols = new StringBuilder();
            for (Mapping.Col col : t.cols) cols.append(cols.length() == 0 ? "" : ", ").append(col.name);
            String sql = "SELECT " + cols + " FROM " + t.name + " WHERE RAW_ID = ? AND EVT_SEQ = ?" + (t.main ? "" : " ORDER BY SEQ");
            List<Object[]> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, rawId);
                ps.setInt(2, evtSeq);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Object[] v = new Object[t.cols.size()];
                        for (int i = 0; i < v.length; i++) v[i] = get(rs, i + 1, t.cols.get(i).type);
                        out.add(v);
                    }
                }
            }
            return out;
        }

        /** The same Java types EventMapper produces, so a snapshot read back formats exactly like a parsed one. */
        private static Object get(ResultSet rs, int i, String type) throws SQLException {
            switch (type) {
                case "NUMBER":   return rs.getBigDecimal(i);
                case "INTEGER":  { int v = rs.getInt(i); return rs.wasNull() ? null : v; }
                case "DATE":     return rs.getDate(i);
                case "DATETIME": return rs.getTimestamp(i);
                default:         return rs.getString(i);
            }
        }

        boolean has(String col) { return index(ev.main, col) >= 0; }

        Object get(String col) {
            int i = index(ev.main, col);
            return main == null || i < 0 ? null : main[i];
        }

        /** A main-table value as text (numbers without exponent, see Router.text). */
        String text(String col) { return blankToNull(Router.text(get(col))); }

        Timestamp creationTime() {
            Object v = get("EC_CREATION_TIME");
            return v instanceof Timestamp ? (Timestamp) v : null;
        }

        /** The child table <main table>_<suffix>, or null. */
        Mapping.Table table(String suffix) {
            for (Mapping.Table t : ev.all) if (t.name.equals(ev.main.name + "_" + suffix)) return t;
            return null;
        }

        /** Rows of the child table <main table>_<suffix>, in SEQ (T24) order. */
        List<Object[]> child(String suffix) {
            List<Object[]> l = children.get(ev.main.name + "_" + suffix);
            return l == null ? List.of() : l;
        }
    }

    // ============================================================================================ the four jobs

    /** CUSTOMER_UPDATE: EV_JCCCUSTCARDUPDATE -> CARDPAY.T24_CUSTOMERS, PROCESSOR_FLAG 1 (§8.1, §9.2). */
    final class CustomerUpdate implements PayloadBuilder {
        @Override public String job() { return "CUSTOMER_UPDATE"; }
        @Override public String eventName() { return CUSTOMER_EVENT; }

        @Override public Payload build(Input in) throws SQLException {
            List<String> issues = new ArrayList<>(), notes = new ArrayList<>();
            EventRows s = in.event;
            String cif = s.text("T24_ID");
            // D12 (decided 30 Nov): send the NEWEST snapshot of the CIF. Normally that is this event: its typed rows were
            // inserted moments ago on this connection. After a late arrival a newer one exists and is sent instead.
            if (in.c != null && cif != null) {
                Object[] n = newestSnapshot(in.c, in.mapping, cif);
                if (n != null && !((Long) n[0] == s.rawId && (Integer) n[1] == s.evtSeq)
                        && newer((Timestamp) n[2], (Long) n[0], (Integer) n[1], s.creationTime(), s.rawId, s.evtSeq)) {
                    EventRows newest = EventRows.load(in.c, s.ev, (Long) n[0], (Integer) n[1]);
                    if (newest != null) {
                        s = newest;
                        notes.add("built from the newer snapshot of this CIF: raw " + n[0] + " evt " + n[1] + " (D12)");
                    }
                }
            }
            Map<String, String> row = customerRow(s, s.creationTime(), "1",
                    "the customer processor needs CUSTOMER_NAME and CUSTOMER_SURNAME (handover 8.1); HELD or not = D4 (open)", issues, notes);
            // D4 (open, "decide later" on 1 Dec): a row without name / surname stays PENDING with the issue above. If D4
            // becomes HELD, it is set here, like CardRequest does.
            List<Map<String, String>> rows = new ArrayList<>();
            rows.add(row);
            Payload p = Payload.of(job(), eventName(), in.event.rawId, rows, issues, notes);
            // D13 (decided 30 Nov, built 1 Dec): forward only on a content change (handover 9.2). Compare the business
            // columns with the latest earlier non-SKIPPED row of this CIF, whatever its status (V24).
            if (in.c != null && cif != null) {
                Object[] last = lastQueued(in.c, job(), cif, in.event.rawId, in.event.evtSeq);
                if (last != null) {
                    Map<String, String> before = firstRow((String) last[2]);
                    if (before == null)
                        notes.add("the last row of this CIF (OUTBOX_ID " + last[0] + ") has no per-job rows to compare with: queued (D13)");
                    else if (sameBusinessContent(before, row))
                        p.status(Router.SKIPPED, "SKIPPED: same customer content as OUTBOX_ID " + last[0] + " (" + last[1]
                                + ") of this CIF (handover 9.2, D13)");
                }
            }
            return p;
        }
    }

    /**
     * CARD_REQUEST: EV_JCCDBCARDREQUEST (route filter ACTION IN (1, 2, 3), D30) -> CARDPAY.T24_CARD_DETAILS (§8.2, §9.2),
     * plus the customer row with PROCESSOR_FLAG 2 inside the same payload (§9.3, §10 suggestion; decision A14).
     */
    final class CardRequest implements PayloadBuilder {
        @Override public String job() { return "CARD_REQUEST"; }
        @Override public String eventName() { return "JCCDBCardRequest"; }

        @Override public Payload build(Input in) throws SQLException {
            List<String> issues = new ArrayList<>(), notes = new ArrayList<>();
            EventRows e = in.event;
            Map<String, String> card = new LinkedHashMap<>();
            card.put("RECID", null);                                     // §8.2: empty for a new card (no card number yet)
            card.put("REQUEST_ID", e.text("T24_ID"));                    // new cards column (§8.2): the request key
            card.put("CUSTOMER_ID", e.text("BASE_CUSTOMER_ID"));
            card.put("LEGAL_ID", e.text("BASE_LEGAL_ID"));
            card.put("ACCOUNT_NUMBER", e.text("PRIMARY_ACCOUNT"));
            card.put("CURRENCY", e.text("PRIMARY_CURRENCY"));
            for (String col : List.of("PRODUCT_CODE", "DAO", "BASE_SUPPLEMENTARY", "BASE_CARD_NUMBER")) card.put(col, e.text(col));
            card.put("BASE_SUPPLEMENTARY", baseSupplementary(e.text("ACTION"), card.get("BASE_SUPPLEMENTARY"), issues, notes));   // D30
            card.put("CARD_DAILY_LIMIT", decimal(e.get("CARD_DAILY_LIMIT"), "CARD_DAILY_LIMIT", issues));   // text -> NUMBER(18,2)
            for (String col : List.of("CUSTOMER_EMBOSSING_NAME", "SUPP_CUSTOMER_ID", "SUPP_LEGAL_ID")) card.put(col, e.text(col));
            // proposed new T24_CARD_DETAILS columns (§8.2 "Fields the request event carries that the table cannot store")
            card.put("T24_ACTION", e.text("ACTION"));
            card.put("NEW_ACCOUNT_NUMBER", e.text("NEW_PRIMARY_ACCOUNT"));
            card.put("OTHER_ACCOUNTS", joined(e, "OTHER_ACCT_NUMBER_GROUP", "OTHER_ACCT_NUMBER", "OTHER_ACCT_NUMBER_GROUP_IDX"));  // D5
            card.put("SOURCE_RAW_ID", String.valueOf(e.rawId));
            card.put("SOURCE_EVENT_ID", e.text("EC_EVENT_ID"));
            if (card.get("REQUEST_ID") == null) issues.add("REQUEST_ID missing (T24_ID): a new card has no other idempotency key (handover 8.2)");
            if (card.get("CUSTOMER_ID") == null) issues.add("CUSTOMER_ID missing (BASE_CUSTOMER_ID): card creation needs the CIF (handover 8.2)");
            if (card.get("ACCOUNT_NUMBER") == null) issues.add("ACCOUNT_NUMBER missing (PRIMARY_ACCOUNT): card creation needs it (handover 8.2)");
            List<Map<String, String>> rows = new ArrayList<>();
            rows.add(card);

            // The customer row travels inside the card payload, so the listener stores both in one transaction (A14).
            // Handover 9.2: "It needs customer data (name, birth date, e-mail). If that is missing, keep the row HELD and
            // raise an alert, instead of sending something the processor will reject." held = the reasons for HELD.
            List<String> held = new ArrayList<>();
            String cif = card.get("CUSTOMER_ID");
            if (cif == null) {
                held.add("no CUSTOMER_ID (BASE_CUSTOMER_ID), so no customer data");
            } else if (in.c == null) {
                issues.add("customer row not added: the customer look-up needs the database (offline preview)");
                held.add("customer data not looked up (offline preview)");
            } else {
                Object[] n = newestSnapshot(in.c, in.mapping, cif);   // D12: the newest snapshot of that CIF
                Mapping.Event cust = in.mapping.byName.get(CUSTOMER_EVENT);
                EventRows s = n == null ? null : EventRows.load(in.c, cust, (Long) n[0], (Integer) n[1]);
                if (s == null) {
                    issues.add("no customer event for CUSTOMER_ID in " + cust.main.name + ": card creation needs a customer row"
                            + " with PROCESSOR_FLAG 2 (handover 8.2); T24 request 2");
                    held.add("no customer event for CUSTOMER_ID (T24 request 2)");
                } else {
                    notes.add("customer row from the newest snapshot of the CIF: raw " + n[0] + " evt " + n[1] + " (D12)");
                    // D20: UPDATE_RAW from the CARD REQUEST's creation time. With the snapshot's own time, a snapshot
                    // already sent as a CUSTOMER_UPDATE would collide on (CIF, UPDATE_RAW) and the listener would drop
                    // this PROCESSOR_FLAG 2 row as a duplicate.
                    Map<String, String> customer = customerRow(s, e.creationTime(), "2",
                            "card creation needs them (handover 8.1); sent PENDING, HELD is off (D29)", issues, notes);
                    rows.add(customer);
                    // Commented code for HELD status for customer missing value for now.
//                    List<String> missing = new ArrayList<>();
//                    for (String col : CARD_CREATION_NEEDS) if (customer.get(col) == null) missing.add(col);
//                    if (!missing.isEmpty()) held.add("customer data missing for card creation: " + String.join(", ", missing));
                }
            }
            Payload p = Payload.of(job(), eventName(), e.rawId, rows, issues, notes);
            // D29 (7 Dec 2026, your instruction): HELD is switched off for card requests. A row that would have been HELD
            // is queued PENDING and sent; the HELD reason is still kept in LAST_ERROR (prefix "PENDING (HELD off): ") so
            // these rows can be found in T24_OUTBOX and reported. Restore HELD: remove the "// " prefix of the HELD line
            // and delete the PENDING line below it.
//            if (!held.isEmpty()) p.status(Router.HELD, "HELD: " + String.join("; ", held) + " (handover 9.2)");
            if (!held.isEmpty()) p.status(Router.PENDING, "PENDING (HELD off, D29): " + String.join("; ", held) + " (handover 9.2)");
            // D6 (open): nothing releases a HELD row automatically yet. By hand: V45 (delete it, then route-dryrun save).
            return p;
        }

        /**
         * D30 (8 Dec 2026, T24 team): ACTION on MB2.H.DBCARD.REQUEST is 1 = New Base Card, 2 = New Supplementary Card,
         * 3 = Add/Amend/Delete Account(s). BASE.SUPPLEMENTARY is "1" (Base) for ACTION 1 or 3 and "2" (Supplementary)
         * for ACTION 2. T24 sends the value; when it is empty, the default is filled in here (noted). A value that
         * disagrees with ACTION is kept as T24 sent it and reported as a data issue. Package-private: tests.
         */
        static String baseSupplementary(String action, String sent, List<String> issues, List<String> notes) {
            String expected = "1".equals(action) || "3".equals(action) ? "1" : "2".equals(action) ? "2" : null;
            if (expected == null) {
                issues.add("ACTION " + (action == null ? "missing" : "'" + action + "'")
                        + " is not 1, 2 or 3 (D30): BASE_SUPPLEMENTARY not checked");
                return sent;
            }
            if (sent == null) {
                notes.add("BASE_SUPPLEMENTARY empty: defaulted to " + expected + " for ACTION " + action + " (D30)");
                return expected;
            }
            if (!expected.equals(sent))
                issues.add("BASE_SUPPLEMENTARY '" + sent + "' does not match ACTION " + action + " (expected " + expected + ", D30)");
            return sent;
        }
    }

    /** CARD_CHANGE: EV_JCCDBCARDCHANGE -> CARDPAY.T24_CARD_DETAILS, existing card: RECID = card number (§8.2, §9.2). */
    final class CardChange implements PayloadBuilder {
        @Override public String job() { return "CARD_CHANGE"; }
        @Override public String eventName() { return "JCCDBCardChange"; }

        @Override public Payload build(Input in) throws SQLException {
            List<String> issues = new ArrayList<>(), notes = new ArrayList<>();
            EventRows e = in.event;
            Map<String, String> card = new LinkedHashMap<>();
            card.put("RECID", e.text("T24_ID"));                         // the card number (PAN)
            card.put("CURR_NO", e.text("CURR_NO"));                      // with RECID the cards-side unique key
            card.put("CUSTOMER_ID", e.text("CUSTOMER_ID"));
            card.put("LEGAL_ID", e.text("LEGAL_ID"));
            card.put("ACCOUNT_NUMBER", first(e, "ACCOUNT_NUMBER", "ACCOUNT_NUMBER", null, null, notes, "ACCOUNT_NUMBER_IDX"));  // D7
            card.put("CURRENCY", e.text("CURRENCY"));
            for (String col : List.of("PRODUCT_CODE", "DAO", "BASE_SUPPLEMENTARY", "BASE_CARD_NUMBER")) card.put(col, e.text(col));
            card.put("CARD_DAILY_LIMIT", decimal(e.get("CARD_DAILY_LIMIT"), "CARD_DAILY_LIMIT", issues));
            for (String col : List.of("CUSTOMER_EMBOSSING_NAME", "SUPP_CUSTOMER_ID", "SUPP_LEGAL_ID", "PRODUCT", "CARD_STATUS"))
                card.put(col, e.text(col));
            card.put("ISSUE_DATE", yyyymmdd(e.get("ISSUE_DATE")));      // VARCHAR2(8) yyyymmdd on the cards side
            card.put("EXPIRY_DATE", yyyymmdd(e.get("EXPIRY_DATE")));
            for (String col : List.of("COMPANY_EMBOSSING_NAME", "RISK_LEVEL", "CUSTOMER_NAME", "SUPP_CUSTOMER_NAME", "CUST_STATUS",
                    "EMPLOYER_CODE", "EMPLOYER_ACCT", "FILE_NAME", "RECORD_STATUS", "AUTHORISER", "CO_CODE", "DEPT_CODE", "AUDITOR_CODE"))
                card.put(col, e.text(col));
            card.put("SUPP_CARD_NUMBER", first(e, "SUPP_CARD_NUMBER", "SUPP_CARD_NUMBER", null, null, notes, "SUPP_CARD_NUMBER_IDX"));
            card.put("INPUTTER", first(e, "INPUTTER", "INPUTTER", null, null, notes, "INPUTTER_IDX"));
            card.put("DATE_TIME", first(e, "DATE_TIME", "DATE_TIME", null, null, notes, "DATE_TIME_IDX"));
            if (card.get("RECID") == null) issues.add("RECID missing (T24_ID): a card change needs the card number (handover 8.2)");
            if (card.get("CURR_NO") == null) issues.add("CURR_NO missing: the listener must reject the row (handover 8)");
            List<Map<String, String>> rows = new ArrayList<>();
            rows.add(card);
            return Payload.of(job(), eventName(), e.rawId, rows, issues, notes);
        }
    }

    /** The second repayment event (D28, 3 Dec): a credit card repaid another way, as T24 accounting entries. */
    String ACCOUNTING_EVENT = "JCCCardAccounting";

    /**
     * CARD_REPAYMENT -> CARDPAY.T24_CARD_REPAYMENTS, keyed by REF_NO (§8.3, §9.2). Two events feed it, each its own route
     * to the same listener (TARGET_NAME CARDS_REPAYMENTS): EV_JCCFTCARDUPDATE (§8.3) and EV_JCCCARDACCOUNTING (D28).
     */
    final class CardRepayment implements PayloadBuilder {
        @Override public String job() { return "CARD_REPAYMENT"; }
        @Override public String eventName() { return "JCCFTCardUpdate"; }
        @Override public List<String> eventNames() { return List.of(eventName(), ACCOUNTING_EVENT); }

        @Override public Payload build(Input in) {
            return ACCOUNTING_EVENT.equals(in.event.ev.name) ? fromAccounting(in.event) : fromFundsTransfer(in.event);
        }

        /** JCCFTCardUpdate: one repayment per event (§8.3). */
        private Payload fromFundsTransfer(EventRows e) {
            List<String> issues = new ArrayList<>(), notes = new ArrayList<>();
            Map<String, String> row = new LinkedHashMap<>();
            row.put("REF_NO", e.text("T24_ID"));                                   // the funds transfer reference: unique key
            row.put("CARD_NUM", e.text("CARD_NUM"));                               // xsd:decimal: plain digits, no exponent
            row.put("DEBIT_ACCT_NO", e.text("DEBIT_ACCT_NO"));
            List<String> held = new ArrayList<>();
            row.put("CREDIT_AMOUNT", repaymentAmount(e.get("AMOUNT_CREDITED"), issues, held));   // "EUR300.00" -> "300.00" (D27)
            row.put("DEBIT_CURRENCY", e.text("CURR_CODE"));                        // to confirm against a real message (§8.3)
            row.put("DEBIT_VALUE_DATE", yyyymmdd(e.get("CREDIT_VALUE_DATE")));
            if (row.get("REF_NO") == null) issues.add("REF_NO missing (T24_ID): the cards-side unique key (handover 8.3)");
            // the repayment processor posts CreateAccountTransaction with these (handover 8.3): report when one is missing
            String[][] needed = {{"CARD_NUM", "CARD_NUM"}, {"DEBIT_ACCT_NO", "DEBIT_ACCT_NO"}, {"CREDIT_AMOUNT", "AMOUNT_CREDITED"},
                                 {"DEBIT_CURRENCY", "CURR_CODE"}, {"DEBIT_VALUE_DATE", "CREDIT_VALUE_DATE"}};
            for (String[] n : needed)
                if (row.get(n[0]) == null) issues.add(n[0] + " missing (" + n[1] + "): the repayment processor needs it (handover 8.3)");
            // D8 (open): which RECORD_STATUS values are final goes into route 4's FILTER_SQL, not into this builder.
            List<Map<String, String>> rows = new ArrayList<>();
            rows.add(row);
            Payload p = Payload.of(job(), e.ev.name, e.rawId, rows, issues, notes);
            // §8.3 "for EUR only" and §9.2 "keep the row HELD and raise an alert, instead of sending something the processor
            // will reject": a repayment in another currency is not sent (D27). Router logs the ALERT; release by hand: V45.
            if (!held.isEmpty()) p.status(Router.HELD, "HELD: " + String.join("; ", held) + " (handover 8.3, 9.2)");
            return p;
        }

        /**
         * JCCCardAccounting (D28): the same T24_CARD_REPAYMENTS row, read from the event's accounting entries
         * (EV_JCCCARDACCOUNTING_ENTRY_DETAILS). One repayment per event, one row:
         *   - the repayment entry = the entry with an ACCOUNT_ID and a negative AMOUNT_LCY: the customer account debited.
         *     The other entries (the card side's credit, a fee on a P&L category) are not sent.
         *   - REF_NO = its TRANS_REFERENCE (the FT reference; else its block's GROUP_IDENTIFIER, with a note). It is also
         *     the BUSINESS_KEY, as for JCCFTCardUpdate, so a repayment T24 publishes in both events is stored once.
         *   - DEBIT_ACCT_NO = ACCOUNT_ID, CREDIT_AMOUNT = the AMOUNT_LCY without its sign, DEBIT_CURRENCY = CURRENCY,
         *     DEBIT_VALUE_DATE = VALUE_DATE (T24 sends yyyymmdd).
         *   - CARD_NUM: the event has no card number field. Sent empty with an issue until D28 says where it is.
         * HELD with an ALERT (§9.2 "instead of sending something the processor will reject"), the reason in LAST_ERROR:
         * no repayment entry, more than one, a reversal (REVERSAL_MARKER; reversals are not routed, D24), a currency
         * other than EUR (§8.3, D27).
         */
        private Payload fromAccounting(EventRows e) {
            List<String> issues = new ArrayList<>(), notes = new ArrayList<>(), held = new ArrayList<>();
            Mapping.Table dt = e.table("ENTRY_DETAILS"), bt = e.table("ENTRYBALANCE");
            List<Object[]> entries = e.child("ENTRY_DETAILS"), blocks = e.child("ENTRYBALANCE");
            Object[] debit = null;
            int debits = 0;
            for (Object[] en : entries) {
                BigDecimal a = amount(value(dt, en, "AMOUNT_LCY"));
                if (text(value(dt, en, "ACCOUNT_ID")) != null && a != null && a.signum() < 0 && debits++ == 0) debit = en;
            }
            if (debits == 0) held.add("no entry with ACCOUNT_ID and a negative AMOUNT_LCY: the repayment entry cannot be identified");
            if (debits > 1) held.add(debits + " entries with ACCOUNT_ID and a negative AMOUNT_LCY: which one is the repayment is not defined");
            if (debits > 1) notes.add("the first of " + debits + " debit entries is shown");

            Map<String, String> row = new LinkedHashMap<>();
            String ref = text(value(dt, debit, "TRANS_REFERENCE"));
            if (ref == null && debit != null) {
                Object pos = value(dt, debit, "ENTRYBALANCE_POS");
                int i = pos instanceof Number ? ((Number) pos).intValue() - 1 : -1;
                ref = i >= 0 && i < blocks.size() ? text(value(bt, blocks.get(i), "GROUP_IDENTIFIER")) : null;
                if (ref != null) notes.add("REF_NO from GROUP_IDENTIFIER: the repayment entry has no TRANS_REFERENCE");
            }
            row.put("REF_NO", ref);
            row.put("CARD_NUM", null);                                              // not in the event (D28)
            row.put("DEBIT_ACCT_NO", text(value(dt, debit, "ACCOUNT_ID")));
            BigDecimal a = amount(value(dt, debit, "AMOUNT_LCY"));
            row.put("CREDIT_AMOUNT", a == null ? null : decimal(a.abs(), "CREDIT_AMOUNT", issues));   // "-1000.00" -> "1000.00"
            String currency = text(value(dt, debit, "CURRENCY"));
            row.put("DEBIT_CURRENCY", currency);
            row.put("DEBIT_VALUE_DATE", text(value(dt, debit, "VALUE_DATE")));      // T24 yyyymmdd text
            if (currency != null && !REPAYMENT_CURRENCY.equalsIgnoreCase(currency.trim()))
                held.add("CURRENCY " + currency.trim().toUpperCase(java.util.Locale.ROOT) + ": only " + REPAYMENT_CURRENCY + " is supported");
            if (text(value(dt, debit, "REVERSAL_MARKER")) != null)
                held.add("REVERSAL_MARKER set: a reversal is not a repayment (reversals are not routed, D24)");

            if (ref == null) issues.add("REF_NO missing (TRANS_REFERENCE, GROUP_IDENTIFIER): the cards-side unique key (handover 8.3)");
            issues.add("CARD_NUM missing: JCCCardAccounting carries no card number (D28); the repayment processor needs it (handover 8.3)");
            String[][] needed = {{"DEBIT_ACCT_NO", "ACCOUNT_ID"}, {"CREDIT_AMOUNT", "AMOUNT_LCY"},
                                 {"DEBIT_CURRENCY", "CURRENCY"}, {"DEBIT_VALUE_DATE", "VALUE_DATE"}};
            if (debit != null)
                for (String[] n : needed)
                    if (row.get(n[0]) == null) issues.add(n[0] + " missing (" + n[1] + "): the repayment processor needs it (handover 8.3)");

            List<Map<String, String>> rows = new ArrayList<>();
            rows.add(row);
            Payload p = Payload.of(job(), e.ev.name, e.rawId, rows, issues, notes).businessKey(ref);
            if (!held.isEmpty()) p.status(Router.HELD, "HELD: " + String.join("; ", held) + " (handover 8.3, 9.2; D28)");
            return p;
        }
    }

    /** An amount as a number: "-1000.00", "1000,00", a NUMBER column. Null when absent or not a number. */
    static BigDecimal amount(Object v) {
        if (v instanceof BigDecimal) return (BigDecimal) v;
        if (v instanceof Number) return new BigDecimal(v.toString());
        String s = v == null ? null : v.toString().trim();
        if (s == null || s.isEmpty() || (s.indexOf(',') >= 0 && s.indexOf('.') >= 0)) return null;
        try { return new BigDecimal(s.replace(',', '.')); } catch (NumberFormatException ex) { return null; }
    }

    /** A value as trimmed text, null when blank. */
    static String text(Object v) { return blankToNull(v == null ? null : Router.text(v)); }

    // ============================================================================================ shared rules

    /** Customer fields T24 publishes in no event today (§8.1 "Gap, ask T24"; T24 request 1). Taken from the event once present. */
    List<String> CUSTOMER_GAP = List.of("CUSTOMER_NAME", "CUSTOMER_SURNAME", "BIRTH_DATE", "TITLE_CODE", "CUST_EMAIL");

    /**
     * What card creation needs from the customer row (§8.1: "CUSTOMER_NAME and CUSTOMER_SURNAME (customer processor).
     * For card creation also e-mail, birth date and the 10-digit client code"). TITLE_CODE is not here: §8.2 lists
     * title code 03 among the cards side's defaults. Any of these missing -> the card request was HELD (§9.2); that check
     * is commented out in CardRequest (4 Dec) and HELD is off for card requests (D29), so the row is PENDING with an issue.
     */
    List<String> CARD_CREATION_NEEDS = List.of("CUSTOMER_NAME", "CUSTOMER_SURNAME", "CUST_EMAIL", "BIRTH_DATE", "JCC_CLIENT_CODE");

    /** Left out of the D13 comparison: they change with every event, the content does not (D13). */
    List<String> NOT_COMPARED = List.of("UPDATE_RAW", "UPDATE_DATE");

    /**
     * One T24_CUSTOMERS row (§8.1) from a customer snapshot. updateTime gives UPDATE_RAW / UPDATE_DATE (D1, D20);
     * gapNote says what the missing customer fields mean for this job.
     */
    static Map<String, String> customerRow(EventRows s, Timestamp updateTime, String processorFlag, String gapNote,
                                           List<String> issues, List<String> notes) {
        Map<String, String> r = new LinkedHashMap<>();
        String cif = s.text("T24_ID");
        r.put("CIF", cif);
        r.put("UPDATE_RAW", updateRaw(updateTime));                  // D1: yymmddhhmiss
        r.put("UPDATE_DATE", updateDate(updateTime));                // D1: yyyy-mm-dd hh:mi:ss
        for (String col : List.of("NATIONALITY", "RESIDENCE", "CUST_LEGAL_STAT", "L_ID_DOC_SERIE", "SECTOR", "ACCOUNT_OFFICER",
                "RES_TOWN", "COUNTRY_RES", "POST_CODE_RES"))
            r.put(col, s.text(col));
        // §10 "first value": by T24 position (the index), never alphabetical
        r.put("LEGAL_ID", first(s, "LEGAL_ID", "LEGAL_ID", null, null, notes, "LEGAL_ID_GROUP_IDX"));
        // §10 "language-aware for addresses": all four from ONE language. Which language = D2 (open). Built default: the
        // language of the first address value in T24 order. Change it in addressLanguage() only.
        String lang = addressLanguage(s);
        for (String col : List.of("STREET", "ADDRESS", "COUNTRY", "POST_CODE"))   // the 8.1 column order
            for (String[] f : ADDRESS_FIELDS) if (f[0].equals(col)) r.put(col, addressField(s, f, lang, issues, notes));
        r.put("RES_STREET", first(s, "RES_STREET", "RES_STREET", null, null, notes, "RES_STREET_IDX"));
        r.put("PHONE_1", first(s, "PHONE1", "PHONE1", null, null, notes, "PHONE1_GROUP_IDX"));
        r.put("CUST_RES_PHONE", first(s, "CUST_RES_PHONE", "CUST_RES_PHONE", null, null, notes,
                "CUST_RES_PHONE_GROUP_IDX", "CUST_RES_PHONE_SUB_GROUP_IDX"));
        r.put("CUST_OFF_PHONE", first(s, "CUST_OFF_PHONE", "CUST_OFF_PHONE", null, null, notes,
                "CUST_OFF_PHONE_GROUP_IDX", "CUST_OFF_PHONE_SUB_GROUP_IDX"));
        r.put("CUST_MOBILE_ADD", first(s, "CUST_MOBILE_ADD", "CUST_MOBILE_ADD", null, null, notes,   // the one JCC uses; D7
                "CUST_MOBILE_ADD_GROUP_IDX", "CUST_MOBILE_ADD_SUB_GROUP_IDX"));
        r.put("JCC_CLIENT_CODE", clientCode(cif, issues));           // CIF left-padded with zeros to 10 digits
        r.put("JCC_CLIENT_HOST_ID", cif);
        r.put("PROCESSOR_FLAG", processorFlag);                      // 1 customer update, 2 with a card request
        List<String> gap = new ArrayList<>();
        for (String col : CUSTOMER_GAP) {
            String v = s.has(col) ? s.text(col) : null;              // picked up without a code change once T24 adds them
            r.put(col, v);
            if (v == null) gap.add(col);
        }
        if (!gap.isEmpty()) issues.add(String.join(", ", gap) + " not in the event (handover 8.1 gap, T24 request 1): " + gapNote);
        if (cif == null) issues.add("CIF missing (T24_ID): the listener must reject the row (handover 8)");
        if (updateTime == null) issues.add("UPDATE_RAW missing (no EC_CREATION_TIME): the listener must reject the row (handover 8)");
        return r;
    }

    /** {cards column, child table suffix, value column, language column, index column or null}. ADDRESS first: only it has an index. */
    String[][] ADDRESS_FIELDS = {
        {"ADDRESS", "ADDRESS", "ADDRESS", "ADDRESS_LANGUAGE", "ADDRESS_IDX"},
        {"STREET", "STREET", "STREET", "STREET_LANGUAGE", null},
        {"COUNTRY", "COUNTRY", "COUNTRY", "COUNTRY_LANGUAGE", null},
        {"POST_CODE", "POST_CODE", "POST_CODE", "POST_CODE_LANGUAGE", null},
    };

    /** D2 default: the language of the first ADDRESS value (lowest ADDRESS_IDX), else of the first STREET, COUNTRY, POST_CODE. */
    static String addressLanguage(EventRows s) {
        for (String[] f : ADDRESS_FIELDS) {
            Mapping.Table t = s.table(f[1]);
            if (t == null) continue;
            for (Object[] row : ordered(t, s.child(f[1]), f[4] == null ? new String[0] : new String[]{f[4]}))
                if (blankToNull(Router.text(value(t, row, f[2]))) != null) return Router.text(value(t, row, f[3]));
        }
        return null;
    }

    private static String addressField(EventRows s, String[] f, String lang, List<String> issues, List<String> notes) {
        String[] idx = f[4] == null ? new String[0] : new String[]{f[4]};
        String v = first(s, f[1], f[2], f[3], lang, notes, idx);
        if (v == null && first(s, f[1], f[2], null, null, new ArrayList<>(), idx) != null)
            issues.add(f[0] + " has no value in the address language (D2): sent as null");
        return v;
    }

    /**
     * The first value of a repeating field (§10 "first value"): lowest index column(s), then lowest SEQ (T24 order).
     * langCol != null: only rows whose language equals lang. Several values: a note says the first one is sent.
     */
    static String first(EventRows e, String suffix, String valueCol, String langCol, String lang, List<String> notes, String... idxCols) {
        Mapping.Table t = e.table(suffix);
        if (t == null) return null;
        List<String> values = new ArrayList<>();
        for (Object[] row : ordered(t, e.child(suffix), idxCols)) {
            if (langCol != null && !Objects.equals(Router.text(value(t, row, langCol)), lang)) continue;
            String v = blankToNull(Router.text(value(t, row, valueCol)));
            if (v != null) values.add(v);
        }
        if (values.size() > 1) notes.add(valueCol + ": " + values.size() + " values in the event, the first in T24 order is sent");
        return values.isEmpty() ? null : values.get(0);
    }

    /** Every value of a repeating field in T24 order, comma-separated. D5 (open): delimited list or a child table. */
    static String joined(EventRows e, String suffix, String valueCol, String... idxCols) {
        Mapping.Table t = e.table(suffix);
        if (t == null) return null;
        List<String> values = new ArrayList<>();
        for (Object[] row : ordered(t, e.child(suffix), idxCols)) {
            String v = blankToNull(Router.text(value(t, row, valueCol)));
            if (v != null) values.add(v);
        }
        return values.isEmpty() ? null : String.join(",", values);
    }

    /** The rows sorted by the index columns (nulls last); rows with equal indexes keep their SEQ order (stable sort). */
    private static List<Object[]> ordered(Mapping.Table t, List<Object[]> rows, String... idxCols) {
        List<Object[]> l = new ArrayList<>(rows);
        for (int k = idxCols.length - 1; k >= 0; k--) {
            String col = idxCols[k];
            l.sort(Comparator.comparing((Object[] r) -> number(value(t, r, col)), Comparator.nullsLast(Comparator.naturalOrder())));
        }
        return l;
    }

    // ============================================================================================ D12: newest customer snapshot

    /** D12: {RAW_ID, EVT_SEQ, EC_CREATION_TIME} of the newest snapshot of a CIF, or null. Same order as V22. */
    static Object[] newestSnapshot(Connection c, Mapping mapping, String cif) throws SQLException {
        Mapping.Event ev = mapping.byName.get(CUSTOMER_EVENT);
        if (ev == null) return null;
        // NULLS LAST written out: in Oracle a DESC sort puts nulls FIRST. No index on T24_ID yet: D21 in docs/decision_pending.md
        String sql = "SELECT RAW_ID, EVT_SEQ, EC_CREATION_TIME FROM " + ev.main.name + " WHERE T24_ID = ? "
                + "ORDER BY EC_CREATION_TIME DESC NULLS LAST, RAW_ID DESC, EVT_SEQ DESC FETCH FIRST 1 ROW ONLY";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, cif);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Object[]{rs.getLong(1), rs.getInt(2), rs.getTimestamp(3)};
            }
        }
    }

    /**
     * D13: {OUTBOX_ID, STATUS, PAYLOAD} of the latest earlier non-SKIPPED row of this job and business key, or null.
     * Same as V24. The routed event's own row (a dry run of an event already queued) is left out. Rows queued earlier in
     * the same transaction count (another event of the same Batch message), because Router inserts event by event.
     */
    static Object[] lastQueued(Connection c, String job, String key, long rawId, int evtSeq) throws SQLException {
        String sql = "SELECT OUTBOX_ID, STATUS, PAYLOAD FROM T24_OUTBOX WHERE JOB_NAME = ? AND BUSINESS_KEY = ? AND STATUS <> 'SKIPPED' "
                + "AND NOT (SOURCE_RAW_ID = ? AND SOURCE_EVT_SEQ = ?) ORDER BY OUTBOX_ID DESC FETCH FIRST 1 ROW ONLY";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, job);
            ps.setString(2, key);
            ps.setLong(3, rawId);
            ps.setInt(4, evtSeq);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3)};
            }
        }
    }

    /** The first element of "rows" in a stored payload, as column -> text; null when the payload has no per-job rows. */
    @SuppressWarnings("unchecked")
    static Map<String, String> firstRow(String payload) {
        try {
            Object root = Json.parse(payload);
            if (!(root instanceof Map)) return null;
            Object rows = ((Map<String, Object>) root).get("rows");
            if (!(rows instanceof List) || ((List<Object>) rows).isEmpty() || !(((List<Object>) rows).get(0) instanceof Map)) return null;
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) ((List<Object>) rows).get(0)).entrySet())
                out.put(e.getKey(), e.getValue() == null ? null : e.getValue().toString());
            return out;
        } catch (RuntimeException e) {
            return null;   // not JSON we can read: treated as "nothing to compare with"
        }
    }

    /** D13: the same business content = every column equal (a missing column counts as null), except NOT_COMPARED. */
    static boolean sameBusinessContent(Map<String, String> a, Map<String, String> b) {
        java.util.Set<String> cols = new java.util.LinkedHashSet<>(a.keySet());
        cols.addAll(b.keySet());
        for (String col : cols)
            if (!NOT_COMPARED.contains(col) && !Objects.equals(a.get(col), b.get(col))) return false;
        return true;
    }

    /** D12 order (EC_CREATION_TIME DESC NULLS LAST, RAW_ID DESC, EVT_SEQ DESC): is event a newer than event b? */
    static boolean newer(Timestamp ta, long rawA, int seqA, Timestamp tb, long rawB, int seqB) {
        if (ta != null && tb != null && !ta.equals(tb)) return ta.after(tb);
        if ((ta == null) != (tb == null)) return ta != null;
        if (rawA != rawB) return rawA > rawB;
        return seqA > seqB;
    }

    // ============================================================================================ value formats

    DateTimeFormatter UPDATE_RAW = DateTimeFormatter.ofPattern("yyMMddHHmmss");
    DateTimeFormatter UPDATE_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** D1: UPDATE_RAW = yymmddhhmiss from EC_CREATION_TIME (already in the consumer's zone, §6 timestamps.zone). */
    static String updateRaw(Timestamp t) { return t == null ? null : t.toLocalDateTime().format(UPDATE_RAW); }

    /** D1: UPDATE_DATE = yyyy-mm-dd hh:mi:ss. */
    static String updateDate(Timestamp t) { return t == null ? null : t.toLocalDateTime().format(UPDATE_DATE); }

    /** §8.1: JCC_CLIENT_CODE = the CIF left-padded with zeros to 10 digits. Not set (issue) when the CIF is not 1-10 digits. */
    static String clientCode(String cif, List<String> issues) {
        if (cif == null) return null;
        if (!cif.matches("\\d{1,10}")) {
            issues.add("JCC_CLIENT_CODE not set: the CIF is not 1 to 10 digits (handover 8.1)");
            return null;
        }
        return "0".repeat(10 - cif.length()) + cif;
    }

    /**
     * An amount as NUMBER(18,2) text with a '.' decimal point: §8.3 "Text such as 1000,00, must be parsed", §8.2
     * CARD_DAILY_LIMIT "arrives as text". "1000,00" and "1000" give "1000.00". A value that cannot be read is sent as
     * received, with an issue (never guessed).
     */
    static String decimal(Object v, String col, List<String> issues) {
        if (v == null) return null;
        BigDecimal d;
        if (v instanceof BigDecimal) {
            d = (BigDecimal) v;
        } else {
            String s = v.toString().trim();
            if (s.isEmpty()) return null;
            if (s.indexOf(',') >= 0 && s.indexOf('.') >= 0) {
                issues.add(col + ": both ',' and '.' in the amount, sent as received");
                return s;
            }
            try {
                d = new BigDecimal(s.replace(',', '.'));
            } catch (NumberFormatException e) {
                issues.add(col + ": not a number, sent as received");
                return s;
            }
        }
        BigDecimal n = d.scale() > 2 ? d.stripTrailingZeros() : d;
        if (n.scale() > 2) {
            issues.add(col + ": more than 2 decimals, sent as received");
            return d.toPlainString();
        }
        return n.setScale(2).toPlainString();
    }

    /** The one currency the repayment processor posts (§8.3: "CreateAccountTransaction/V2 for EUR only"). */
    String REPAYMENT_CURRENCY = "EUR";

    /** An amount with its currency code in front, as T24 sends AMOUNT_CREDITED: 3 letters, then the number ("EUR300.00"). */
    java.util.regex.Pattern CURRENCY_AND_AMOUNT = java.util.regex.Pattern.compile("([A-Za-z]{3})\\s*([-+]?[0-9][0-9.,]*)");

    /**
     * CREDIT_AMOUNT from AMOUNT_CREDITED (§8.3: "Text such as 1000,00, must be parsed into NUMBER(18,2)"; D27). T24 puts
     * the currency code in front of the amount, e.g. "EUR300.00" (UAT, 2 Dec 2026). The code is removed and the number
     * is read by decimal(): "EUR300.00" -> "300.00", "EUR1000,00" -> "1000.00". A value without a code is read by
     * decimal() as before ("1000,00" -> "1000.00").
     * Only EUR is supported: another code adds a reason to 'held' (the row becomes HELD, not sent) and the value is kept
     * as received, never converted. The reason names the currency code, never the amount (§9.5 point 5).
     * A value decimal() cannot read is sent as received, code included, with its issue (D23).
     */
    static String repaymentAmount(Object v, List<String> issues, List<String> held) {
        if (!(v instanceof String)) return decimal(v, "CREDIT_AMOUNT", issues);
        String s = ((String) v).trim();
        java.util.regex.Matcher m = CURRENCY_AND_AMOUNT.matcher(s);
        if (!m.matches()) return decimal(s, "CREDIT_AMOUNT", issues);
        String currency = m.group(1).toUpperCase(java.util.Locale.ROOT);
        if (!REPAYMENT_CURRENCY.equals(currency)) {
            held.add("CREDIT_AMOUNT in " + currency + ": only " + REPAYMENT_CURRENCY + " is supported");
            return s;
        }
        int before = issues.size();
        String amount = decimal(m.group(2), "CREDIT_AMOUNT", issues);
        return issues.size() > before ? s : amount;
    }

    /** A DATE as yyyymmdd (§8.2 ISSUE_DATE / EXPIRY_DATE VARCHAR2(8); §8.3 DEBIT_VALUE_DATE). */
    static String yyyymmdd(Object v) {
        if (v == null) return null;
        if (v instanceof java.sql.Date) return ((java.sql.Date) v).toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE);
        if (v instanceof Timestamp) return ((Timestamp) v).toLocalDateTime().toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE);
        return v.toString();
    }

    private static Object value(Mapping.Table t, Object[] row, String col) {
        int i = index(t, col);
        return row == null || i < 0 ? null : row[i];
    }

    private static int index(Mapping.Table t, String col) {
        for (int i = 0; i < t.cols.size(); i++) if (t.cols.get(i).name.equals(col)) return i;
        return -1;
    }

    private static Long number(Object v) { return v instanceof Number ? ((Number) v).longValue() : null; }

    private static String blankToNull(String s) { return s == null || s.trim().isEmpty() ? null : s; }
}
