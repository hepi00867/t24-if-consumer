package t24if;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the raw MQ message bytes into XML text:
 *  1. strips any MQRFH2 header(s) (present when T24 IF publishes through JMS),
 *  2. detects the charset: BOM -> XML declaration -> MQ CCSID -> UTF-8.
 * Never throws for odd content: the raw stage must accept everything it is given.
 */
final class MqPayload {
    final String text;
    final String charsetUsed;
    final int headerBytes;

    private MqPayload(String text, String charsetUsed, int headerBytes) {
        this.text = text; this.charsetUsed = charsetUsed; this.headerBytes = headerBytes;
    }

    private static final Pattern DECL = Pattern.compile("^\\s*<\\?xml[^>]*?encoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']");
    private static final Pattern ROOT = Pattern.compile("(?s)^\\s*(?:<\\?.*?\\?>\\s*|<!--.*?-->\\s*)*<\\s*(?:[\\w.-]+:)?([\\w.-]+)");

    static MqPayload of(byte[] data, String format, int ccsid, int encoding) {
        int off = 0;
        String fmt = format == null ? "" : format.trim();
        int bodyCcsid = ccsid;
        int enc = encoding;
        // MQMD.Format = MQHRF2 means an RFH2 header precedes the data. Chains are possible, so loop.
        while ("MQHRF2".equals(fmt) && data.length - off >= 36
                && data[off] == 'R' && data[off + 1] == 'F' && data[off + 2] == 'H' && data[off + 3] == ' ') {
            boolean little = (enc & 0x0F) == 2;                 // MQENC_INTEGER_REVERSED
            int structLen = i32(data, off + 8, little);
            int hEnc = i32(data, off + 12, little);
            int hCcsid = i32(data, off + 16, little);
            String next = new String(data, off + 20, 8, StandardCharsets.ISO_8859_1).trim();
            if (structLen < 36 || off + structLen > data.length) break;   // corrupt header: keep what we have
            off += structLen;
            fmt = next;
            enc = hEnc;
            if (hCcsid > 0) bodyCcsid = hCcsid;                  // 0 / -2 = inherit
        }
        byte[] body = off == 0 ? data : Arrays.copyOfRange(data, off, data.length);
        Charset cs = null;
        int skip = 0;
        String how;
        if (body.length >= 3 && (body[0] & 0xFF) == 0xEF && (body[1] & 0xFF) == 0xBB && (body[2] & 0xFF) == 0xBF) {
            cs = StandardCharsets.UTF_8; skip = 3; how = "BOM";
        } else if (body.length >= 2 && (body[0] & 0xFF) == 0xFE && (body[1] & 0xFF) == 0xFF) {
            cs = StandardCharsets.UTF_16BE; skip = 2; how = "BOM";
        } else if (body.length >= 2 && (body[0] & 0xFF) == 0xFF && (body[1] & 0xFF) == 0xFE) {
            cs = StandardCharsets.UTF_16LE; skip = 2; how = "BOM";
        } else if (body.length >= 2 && body[0] == 0 && body[1] == '<') {
            cs = StandardCharsets.UTF_16BE; how = "UTF-16BE sniff";
        } else if (body.length >= 2 && body[0] == '<' && body[1] == 0) {
            cs = StandardCharsets.UTF_16LE; how = "UTF-16LE sniff";
        } else {
            how = null;
            String head = new String(body, 0, Math.min(body.length, 200), StandardCharsets.ISO_8859_1);
            Matcher m = DECL.matcher(head);
            Charset declared = m.find() ? tryCharset(m.group(1)) : null;
            Charset mq = fromCcsid(bodyCcsid);
            // Prefer the XML declaration, but only if the bytes really ARE valid in that charset. T24/MQ sometimes
            // declare UTF-8 while the bytes are in the MQ CCSID (e.g. 813 = ISO-8859-7 Greek); decoding those as
            // UTF-8 would silently replace every non-ASCII letter with U+FFFD.
            if (declared != null && decodesCleanly(body, declared)) {
                cs = declared; how = "XML declaration";
            } else if (mq != null && decodesCleanly(body, mq)) {
                cs = mq; how = "MQ CCSID " + bodyCcsid + (declared != null ? "; declared " + declared.name() + " does not fit the bytes" : "");
            } else if (declared != null) {
                cs = declared; how = "XML declaration (WARNING: invalid bytes, characters replaced)";
            } else if (mq != null) {
                cs = mq; how = "MQ CCSID " + bodyCcsid + " (WARNING: unmappable bytes)";
            } else {
                cs = StandardCharsets.UTF_8; how = "default";
            }
        }
        String text = new String(body, skip, body.length - skip, cs);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        return new MqPayload(text, cs.name() + " (" + how + ")", off);
    }

    /** Best-effort root element name (without prefix) for the EVENT_TYPE column; null if not XML. */
    static String rootName(String xml) {
        Matcher m = ROOT.matcher(xml.length() > 4000 ? xml.substring(0, 4000) : xml);
        return m.find() ? m.group(1) : null;
    }

    private static boolean decodesCleanly(byte[] b, Charset cs) {
        try {
            cs.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
              .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b));
            return true;
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    private static int i32(byte[] b, int o, boolean little) {
        if (little) return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
        return (b[o + 3] & 0xFF) | (b[o + 2] & 0xFF) << 8 | (b[o + 1] & 0xFF) << 16 | (b[o] & 0xFF) << 24;
    }

    private static Charset tryCharset(String n) {
        try { return Charset.forName(n); } catch (Exception e) { return null; }
    }

    static Charset fromCcsid(int ccsid) {
        switch (ccsid) {
            case 819: return StandardCharsets.ISO_8859_1;
            case 367: return StandardCharsets.US_ASCII;
            case 1208: return StandardCharsets.UTF_8;
            case 1200: case 13488: return StandardCharsets.UTF_16BE;
            case 1202: case 17584: return StandardCharsets.UTF_16LE;
            case 0: return null;
            default:
                Charset c = tryCharset("Cp" + ccsid);
                return c != null ? c : tryCharset("windows-" + ccsid);
        }
    }

}
