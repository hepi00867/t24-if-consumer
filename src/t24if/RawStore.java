package t24if;

import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

/** Stage 1: writes messages unchanged into T24_EVENT_RAW. Duplicates (redelivery) are skipped silently. */
final class RawStore {
    private static final String INSERT =
        "INSERT INTO T24_EVENT_RAW (QMGR, QUEUE_NAME, MSG_ID, CORREL_ID, MQ_PUT_TIME, MQ_FORMAT, MQ_CCSID, "
      + "CHARSET_USED, BACKOUT_COUNT, PAYLOAD_BYTES, EVENT_TYPE, PAYLOAD, MSG_BYTES, STATUS) "
      + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?, 'NEW')";

    /** Inserts all messages in the caller's transaction (caller commits). Returns number of NEW rows (excl. duplicates). */
    static int insert(Connection c, List<MqMsg> msgs) throws SQLException {
        int inserted = 0;
        try (PreparedStatement ps = c.prepareStatement(INSERT)) {
            for (MqMsg m : msgs) {
                String xml = m.payload.text;
                ps.setString(1, m.qmgr);
                ps.setString(2, m.queue);
                ps.setBytes(3, m.msgId);
                ps.setBytes(4, m.correlId);
                if (m.putTime != null) ps.setTimestamp(5, m.putTime); else ps.setNull(5, Types.TIMESTAMP);
                ps.setString(6, m.format == null ? null : m.format.trim());
                ps.setInt(7, m.ccsid);
                ps.setString(8, m.payload.charsetUsed);
                ps.setInt(9, m.backoutCount);
                ps.setInt(10, m.raw.length);
                ps.setString(11, MqPayload.rootName(xml));
                ps.setCharacterStream(12, new StringReader(xml), xml.length());
                ps.setBinaryStream(13, new java.io.ByteArrayInputStream(m.raw), m.raw.length);   // lossless copy of what MQ delivered
                try {
                    ps.executeUpdate();
                    inserted++;
                } catch (SQLException e) {
                    if (e.getErrorCode() == 1) {            // ORA-00001 on UQ_T24_EVENT_RAW_MSG: already stored
                        Log.L.info("Duplicate MQ message skipped (already in T24_EVENT_RAW): msgId=" + hex(m.msgId));
                    } else {
                        throw e;
                    }
                }
            }
        }
        return inserted;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.toString();
    }

    private RawStore() {}
}
