package t24if;

import java.util.ArrayDeque;
import java.util.Deque;

/** Minimal JSON writer and reader (standard library only): objects, arrays, strings, integers, null. */
final class Json {
    private final StringBuilder sb = new StringBuilder(2048);
    private final Deque<boolean[]> open = new ArrayDeque<>();   // one entry per open object/array: {nothing written yet}
    private boolean afterName;

    Json beginObject() { before(); sb.append('{'); open.push(new boolean[]{true}); return this; }
    Json endObject()   { open.pop(); sb.append('}'); return this; }
    Json beginArray()  { before(); sb.append('['); open.push(new boolean[]{true}); return this; }
    Json endArray()    { open.pop(); sb.append(']'); return this; }
    Json name(String n) { before(); quote(sb, n); sb.append(':'); afterName = true; return this; }
    Json value(String v) { before(); if (v == null) sb.append("null"); else quote(sb, v); return this; }
    Json value(long v)   { before(); sb.append(v); return this; }

    @Override public String toString() { return sb.toString(); }

    /**
     * The same JSON, indented by 2 spaces, for reading on the console (run.bat route-dryrun, run.bat parse).
     * Strings are copied unchanged; an empty object or array stays on one line. Meant for JSON this class wrote.
     */
    static String pretty(String json) {
        StringBuilder b = new StringBuilder(json.length() * 2);
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (inString) {
                b.append(ch);
                if (ch == '\\' && i + 1 < json.length()) b.append(json.charAt(++i));
                else if (ch == '"') inString = false;
                continue;
            }
            switch (ch) {
                case '"': inString = true; b.append(ch); break;
                case '{': case '[':
                    char next = i + 1 < json.length() ? json.charAt(i + 1) : ' ';
                    if (next == '}' || next == ']') { b.append(ch).append(next); i++; break; }
                    b.append(ch);
                    newline(b, ++depth);
                    break;
                case '}': case ']': newline(b, --depth); b.append(ch); break;
                case ',': b.append(ch); newline(b, depth); break;
                case ':': b.append(": "); break;
                default:  b.append(ch);
            }
        }
        return b.toString();
    }

    /**
     * Reads JSON text back (D13 compares a new customer row with a stored PAYLOAD): an object becomes a LinkedHashMap,
     * an array an ArrayList, a string a String, a number its text (no digit lost), true/false a Boolean, null null.
     * Throws IllegalArgumentException on text that is not JSON.
     */
    static Object parse(String json) {
        int[] pos = {0};
        Object v = parseValue(json, pos);
        skipWs(json, pos);
        if (pos[0] != json.length()) throw new IllegalArgumentException("JSON: unexpected text at " + pos[0]);
        return v;
    }

    private static Object parseValue(String s, int[] pos) {
        skipWs(s, pos);
        if (pos[0] >= s.length()) throw new IllegalArgumentException("JSON: unexpected end");
        char ch = s.charAt(pos[0]);
        if (ch == '{') {
            pos[0]++;
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            skipWs(s, pos);
            if (s.startsWith("}", pos[0])) { pos[0]++; return m; }
            while (true) {
                skipWs(s, pos);
                String key = parseString(s, pos);
                skipWs(s, pos);
                expect(s, pos, ':');
                m.put(key, parseValue(s, pos));
                skipWs(s, pos);
                if (s.startsWith(",", pos[0])) { pos[0]++; continue; }
                expect(s, pos, '}');
                return m;
            }
        }
        if (ch == '[') {
            pos[0]++;
            java.util.List<Object> l = new java.util.ArrayList<>();
            skipWs(s, pos);
            if (s.startsWith("]", pos[0])) { pos[0]++; return l; }
            while (true) {
                l.add(parseValue(s, pos));
                skipWs(s, pos);
                if (s.startsWith(",", pos[0])) { pos[0]++; continue; }
                expect(s, pos, ']');
                return l;
            }
        }
        if (ch == '"') return parseString(s, pos);
        for (String word : new String[]{"null", "true", "false"})
            if (s.startsWith(word, pos[0])) { pos[0] += word.length(); return word.equals("null") ? null : Boolean.valueOf(word); }
        int start = pos[0];
        while (pos[0] < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos[0])) >= 0) pos[0]++;
        if (start == pos[0]) throw new IllegalArgumentException("JSON: unexpected '" + ch + "' at " + start);
        return s.substring(start, pos[0]);
    }

    private static String parseString(String s, int[] pos) {
        expect(s, pos, '"');
        StringBuilder b = new StringBuilder();
        while (true) {
            if (pos[0] >= s.length()) throw new IllegalArgumentException("JSON: unterminated string");
            char ch = s.charAt(pos[0]++);
            if (ch == '"') return b.toString();
            if (ch != '\\') { b.append(ch); continue; }
            char e = s.charAt(pos[0]++);
            switch (e) {
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'u': b.append((char) Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16)); pos[0] += 4; break;
                default:  b.append(e);   // \" \\ \/
            }
        }
    }

    private static void expect(String s, int[] pos, char c) {
        if (pos[0] >= s.length() || s.charAt(pos[0]) != c) throw new IllegalArgumentException("JSON: expected '" + c + "' at " + pos[0]);
        pos[0]++;
    }

    private static void skipWs(String s, int[] pos) {
        while (pos[0] < s.length() && " \t\r\n".indexOf(s.charAt(pos[0])) >= 0) pos[0]++;
    }

    private static void newline(StringBuilder b, int depth) {
        b.append('\n');
        for (int k = 0; k < depth; k++) b.append("  ");
    }

    /** Writes the ',' between elements; nothing after a name or for the first element. */
    private void before() {
        if (afterName) { afterName = false; return; }
        boolean[] first = open.peek();
        if (first == null) return;
        if (first[0]) first[0] = false; else sb.append(',');
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2);
        quote(b, s);
        return b.toString();
    }

    static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    // U+2028/U+2029 are valid in JSON but break JavaScript consumers: escape them too
                    if (ch < 0x20 || ch == '\u2028' || ch == '\u2029') b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        b.append('"');
    }

    private Json() { }

    static Json create() { return new Json(); }
}
