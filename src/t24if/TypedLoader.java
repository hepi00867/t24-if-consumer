package t24if;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;

/** Stage 2 writer: inserts the rows produced by EventMapper into the typed tables (caller commits). */
final class TypedLoader {
    private final Connection c;
    private final Mapping mapping;
    private final Map<String, PreparedStatement> stmts = new LinkedHashMap<>();

    TypedLoader(Connection c, Mapping mapping) { this.c = c; this.mapping = mapping; }

    /** Remove anything a previous failed/partial attempt left for this message (children go via ON DELETE CASCADE). */
    void deleteExisting(long rawId) throws SQLException {
        for (Mapping.Event ev : mapping.byName.values()) {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + ev.main.name + " WHERE RAW_ID = ?")) {
                ps.setLong(1, rawId);
                ps.executeUpdate();
            }
        }
    }

    void load(long rawId, EventMapper.Result res) throws SQLException {
        Map<Mapping.Table, PreparedStatement> touched = new LinkedHashMap<>();
        try {
            for (EventMapper.Row r : res.rows) {
                PreparedStatement ps = stmts.get(r.table.name);
                if (ps == null) { ps = c.prepareStatement(r.table.insertSql); stmts.put(r.table.name, ps); }
                int i = 1;
                ps.setLong(i++, rawId);
                ps.setInt(i++, r.evtSeq);
                if (!r.table.main) ps.setInt(i++, r.seq);
                for (int k = 0; k < r.values.length; k++) bind(ps, i++, r.table.cols.get(k), r.values[k]);
                ps.addBatch();
                touched.put(r.table, ps);
            }
            for (Map.Entry<Mapping.Table, PreparedStatement> e : touched.entrySet())   // parents first (FK)
                if (e.getKey().main) e.getValue().executeBatch();
            for (Map.Entry<Mapping.Table, PreparedStatement> e : touched.entrySet())
                if (!e.getKey().main) e.getValue().executeBatch();
        } catch (SQLException | RuntimeException e) {
            // The statements are kept for the next message. Rows of this failed message still queued on them (e.g. the
            // child rows when the main insert failed) would be sent with the next message and fail it with ORA-02291,
            // its parent being rolled back. Handover section 6: one message goes to ERROR, the others continue.
            // Found by FunctionalTest.process_databaseRefusesOneMessage_noneOfItsRowsStay_andTheNextMessageLoadsNormally.
            for (PreparedStatement ps : touched.values()) try { ps.clearBatch(); } catch (SQLException ignored) { }
            throw e;
        }
    }

    private static void bind(PreparedStatement ps, int i, Mapping.Col col, Object v) throws SQLException {
        if (v == null) {
            int t;
            switch (col.type) {
                case "NUMBER": case "INTEGER": case "BOOLEAN": t = Types.NUMERIC; break;
                case "DATE": t = Types.DATE; break;
                case "DATETIME": t = Types.TIMESTAMP; break;
                default: t = Types.VARCHAR;
            }
            ps.setNull(i, t);
        } else if (v instanceof BigDecimal) ps.setBigDecimal(i, (BigDecimal) v);
        else if (v instanceof java.sql.Date) ps.setDate(i, (java.sql.Date) v);
        else if (v instanceof Timestamp) ps.setTimestamp(i, (Timestamp) v);
        else if (v instanceof Integer) ps.setInt(i, (Integer) v);
        else ps.setString(i, v.toString());
    }

    void close() {
        for (PreparedStatement ps : stmts.values()) try { ps.close(); } catch (Exception ignored) { }
        stmts.clear();
    }
}
