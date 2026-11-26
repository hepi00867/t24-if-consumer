package t24if;

import java.sql.Timestamp;

/** One message as received from MQ (immutable carrier between MqReceiver and RawStore). */
final class MqMsg {
    final String qmgr, queue, format;
    final byte[] msgId, correlId, raw;
    final Timestamp putTime;
    final int ccsid, encoding, backoutCount;
    final MqPayload payload;

    MqMsg(String qmgr, String queue, byte[] msgId, byte[] correlId, Timestamp putTime, String format,
          int ccsid, int encoding, int backoutCount, byte[] raw) {
        this.qmgr = qmgr; this.queue = queue; this.msgId = msgId; this.correlId = correlId;
        this.putTime = putTime; this.format = format; this.ccsid = ccsid; this.encoding = encoding;
        this.backoutCount = backoutCount; this.raw = raw;
        this.payload = MqPayload.of(raw, format, ccsid, encoding);
    }
}
