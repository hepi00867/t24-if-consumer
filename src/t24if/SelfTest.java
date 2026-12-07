package t24if;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Offline checks (no MQ, no Oracle): XML -> rows mapping and MQ payload decoding. */
final class SelfTest {

    /** parse a.xml b.xml : print what would be written to which table. */
    static void parse(Mapping mapping, String[] args) throws Exception {
        EventMapper mapper = new EventMapper(mapping);
        for (int i = 1; i < args.length; i++) {
            String xml = MqPayload.of(Files.readAllBytes(Paths.get(args[i])), "MQSTR", 0, 273).text;
            System.out.println("== " + args[i]);
            EventMapper.Result r = mapper.map(0, xml);
            for (EventMapper.Row row : r.rows) {
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < row.values.length; k++)
                    if (row.values[k] != null) sb.append(' ').append(row.table.cols.get(k).name).append('=').append(row.values[k]);
                System.out.println(row.table.name + " [evt " + row.evtSeq + (row.table.main ? "" : ", seq " + row.seq) + "]" + sb);
            }
            Router.preview(mapping, r, 0, System.out);   // the JSON routing would queue (handover 9.7 step 2), offline
        }
    }

    static boolean run(Mapping mapping, String dir) throws Exception {
        int fail = 0, ok = 0;
        EventMapper mapper = new EventMapper(mapping);
        File[] files = new File(dir).listFiles((d, n) -> n.endsWith(".xml"));
        if (files == null || files.length == 0) { System.out.println("no sample xml in " + dir); return false; }
        Arrays.sort(files);
        for (File f : files) {
            String xml = MqPayload.of(Files.readAllBytes(f.toPath()), "MQSTR", 0, 273).text;
            try {
                EventMapper.Result r = mapper.map(1, xml);
                boolean batch = f.getName().startsWith("Batch");
                Map<String, Integer> perTable = new LinkedHashMap<>();
                for (EventMapper.Row row : r.rows) perTable.merge(row.table.name, 1, Integer::sum);
                boolean good = r.events == (batch ? 2 : 1) && r.rows.size() > 0;
                // every main table of the events seen must have exactly one row per event
                for (String et : r.eventTypes) {
                    Integer mainRows = perTable.get(mapping.byName.get(et).main.name);
                    good &= mainRows != null && mainRows == r.events;
                }
                System.out.printf("%-4s %-34s events=%d rows=%d tables=%d%n", good ? "OK" : "FAIL", f.getName(), r.events, r.rows.size(), perTable.size());
                if (good) ok++; else fail++;
            } catch (Exception e) {
                System.out.println("FAIL " + f.getName() + ": " + e);
                fail++;
            }
        }
        fail += payloadTests() ? 0 : 1;
        fail += routingTests(mapping, mapper, files, dir) ? 0 : 1;
        System.out.println(fail == 0 ? "ALL SELFTESTS PASSED (" + ok + " files)" : fail + " FAILURE(S)");
        return fail == 0;
    }

    /** Router decisions and outbox payloads, offline (routes without FILTER_SQL, so no database is needed). */
    private static boolean routingTests(Mapping mapping, EventMapper mapper, File[] files, String dir) {
        boolean good = true;
        String q = "TEST_QUEUE";
        // PARKED (ACTIVE_FROM): Timestamp past = Timestamp.valueOf("2000-01-01 00:00:00"), future = Timestamp.valueOf("2999-01-01 00:00:00");
        // While ACTIVE_FROM is parked, every Router.Route below is built without the "past"/"future" argument.
        Timestamp now = new Timestamp(System.currentTimeMillis());
        try {
            // every event of every sample that a handover job reads: the per-job payload (D14, D19) is valid JSON and
            // has the stored part of the 9.3 envelope. Offline: no customer look-up, so row_count is 1 for every job.
            // (Before 1 Dec this checked the generic payload, now PARKED in Router; payload_version was parked by D15.)
            int payloads = 0, bad = 0;
            Map<String, PayloadBuilder> jobs = PayloadBuilder.handoverJobs();
            for (File f : files) {
                EventMapper.Result r = mapper.map(7, MqPayload.of(Files.readAllBytes(f.toPath()), "MQSTR", 0, 273).text);
                good &= check("event name per EVT_SEQ: " + f.getName(), r.eventNames.size() == r.events);
                for (int seq = 1; seq <= r.eventNames.size(); seq++) {
                    String ev = r.eventNames.get(seq - 1);
                    for (PayloadBuilder b : jobs.values()) {
                        if (!b.eventNames().contains(ev)) continue;
                        String p = b.build(new PayloadBuilder.Input(null, mapping,
                                PayloadBuilder.EventRows.of(mapping.byName.get(ev), 7, seq, r))).json;
                        payloads++;
                        if (!JsonCheck.valid(p) || !p.startsWith("{\"job_name\":\"" + b.job() + "\",\"event_name\":\"" + ev
                                + "\",\"source_raw_id\":7,\"row_count\":1,\"rows\":[{")) {
                            bad++;
                            System.out.println("     bad payload " + f.getName() + " evt " + seq + ": " + p);
                        }
                    }
                }
            }
            good &= check("per-job outbox payloads are valid JSON (" + payloads + " events)", bad == 0 && payloads == 15);   // 12 + 3 JCCCardAccounting (D28)

            EventMapper.Result single = mapFile(mapper, dir, "JCCDBCardRequest.xml");
            EventMapper.Result batch = mapFile(mapper, dir, "BatchJCCDBCardRequest.xml");
            // PARKED (ACTIVE_FROM): EventMapper.Result cust = mapFile(mapper, dir, "JCCCustCardUpdate.xml");
            EventMapper.Result credit = mapFile(mapper, dir, "JCCCRCardChange.xml");
            EventMapper.Result repay = mapFile(mapper, dir, "JCCFTCardUpdate.xml");

            List<Router.Route> routes = new ArrayList<>();
            routes.add(new Router.Route(1, q, "JCCDBCardRequest", "CARD_REQUEST", "T", null, true));
            routes.add(new Router.Route(2, q, "JCCDBCardRequest", "CARD_REQUEST", "T", null, false));   // disabled
            routes.add(new Router.Route(3, q, "BatchJCCDBCardRequest", "WRONG", "T", null, true));     // wrapper name
            routes.add(new Router.Route(6, q, "JCCDBCardChange", "NO_SUCH_JOB", "T", null, true));     // no builder (D14)
            routes.add(new Router.Route(7, q, "JCCDBCardChange", "CARD_REPAYMENT", "T", null, true));  // builder of another event
            // PARKED (ACTIVE_FROM): routes.add(new Router.Route(4, q, "JCCCustCardUpdate", "CUSTOMER_UPDATE", "T", null, future, true));
            Router.Route broken = new Router.Route(5, q, "JCCFTCardUpdate", "CARD_REPAYMENT", "T", null, true);
            routes.add(broken);
            Router router = Router.offline(mapping, routes);
            broken.problem = "test: invalid FILTER_SQL";

            List<Router.Decision> d = router.decide(null, 7, q, now, single, true, false);
            good &= check("enabled route queues, disabled route ignored",
                    d.size() == 1 && d.get(0).route.id == 1 && d.get(0).skip == null && JsonCheck.valid(d.get(0).payload));
            // D29 (7 Dec): HELD is off for card requests; the would-be HELD reason is kept with the PENDING row
//            good &= check("card request without customer data is HELD (handover 9.2)", Router.HELD.equals(d.get(0).status)
//                    && d.get(0).reason != null && d.get(0).reason.startsWith("HELD: "));
            good &= check("card request without customer data is PENDING, HELD off (D29)", Router.PENDING.equals(d.get(0).status)
                    && d.get(0).reason != null && d.get(0).reason.startsWith("PENDING (HELD off, D29): "));
            String key = Router.text(single.rows.get(0).values[colIndex(single.rows.get(0).table, "T24_ID")]);
            good &= check("business key = T24_ID", key != null && key.equals(d.get(0).businessKey));

            d = router.decide(null, 7, q, now, batch, true, false);
            good &= check("Batch wrapper: one decision per event", d.size() == 2 && d.get(0).evtSeq == 1 && d.get(1).evtSeq == 2
                    && d.get(0).skip == null && d.get(1).skip == null);

            d = router.decide(null, 7, "OTHER_QUEUE", now, single, true, false);
            good &= check("other queue: not routed", d.size() == 1 && d.get(0).route == null);
            d = router.decide(null, 7, q, now, credit, true, false);
            good &= check("event without a route: not routed", d.size() == 1 && d.get(0).route == null);

            // PARKED (ACTIVE_FROM):
            // d = router.decide(null, 7, q, now, cust, true, false);
            // good &= check("received before ACTIVE_FROM: not queued", d.size() == 1 && d.get(0).route != null
            //         && d.get(0).skip != null && d.get(0).skip.contains("ACTIVE_FROM") && d.get(0).payload == null);

            good &= check("Batch wrapper name as EVENT_TYPE is flagged", routes.get(2).problem != null && routes.get(2).problem.contains("Batch"));
            good &= check("job without a payload builder is flagged (D14)", routes.get(3).problem != null
                    && routes.get(3).problem.contains("no payload builder"));
            good &= check("job on an event its builder does not read is flagged", routes.get(4).problem != null
                    && routes.get(4).problem.contains("builds its payload from JCCFTCardUpdate"));
            boolean threw = false;
            try { router.decide(null, 7, q, now, repay, true, false); } catch (IllegalStateException e) { threw = true; }
            good &= check("unusable route fails the message", threw);

            d = router.decide(null, 7, q, now, single, false, true);
            good &= check("dry-run reports disabled routes with a payload", d.size() == 2 && d.get(1).route.id == 2
                    && d.get(1).skip.contains("disabled") && d.get(1).payload != null);
            d = router.decide(null, 7, q, now, repay, true, true);
            good &= check("dry-run reports an unusable route instead of failing", d.size() == 1 && d.get(0).skip.contains("unusable"));
        } catch (Exception e) {
            good &= check("routing tests: " + e, false);
        }
        good &= check("JSON escaping", Json.quote("a\"b\\c\nd\te\u0001Α").equals("\"a\\\"b\\\\c\\nd\\te\\u0001Α\""));
        good &= check("JSON writer commas/nesting", Json.create().beginObject().name("a").value(1).name("b").beginArray()
                .value("x").value((String) null).beginObject().endObject().endArray().name("c").beginObject().endObject()
                .endObject().toString().equals("{\"a\":1,\"b\":[\"x\",null,{}],\"c\":{}}"));
        good &= check("text(): number without exponent", "1000.5".equals(Router.text(new java.math.BigDecimal("1.0005E+3"))));
        good &= check("text(): timestamp", "2026-10-20T14:58:00.000".equals(Router.text(Timestamp.valueOf("2026-10-20 14:58:00"))));
        return good;
    }

    private static EventMapper.Result mapFile(EventMapper mapper, String dir, String file) throws Exception {
        return mapper.map(7, MqPayload.of(Files.readAllBytes(Paths.get(dir, file)), "MQSTR", 0, 273).text);
    }

    private static int colIndex(Mapping.Table t, String col) {
        for (int i = 0; i < t.cols.size(); i++) if (t.cols.get(i).name.equals(col)) return i;
        return -1;
    }

    /** Small JSON syntax check for the payload tests (the JDK has no JSON parser). Also used by test/t24if/RouterTest. */
    static final class JsonCheck {
        private final String s;
        private int i;

        private JsonCheck(String s) { this.s = s; }

        static boolean valid(String s) {
            if (s == null) return false;
            try {
                JsonCheck p = new JsonCheck(s);
                p.value();
                p.ws();
                return p.i == s.length();
            } catch (RuntimeException e) {
                return false;
            }
        }

        private void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }

        private char peek() {
            ws();
            if (i >= s.length()) throw new IllegalStateException("end of input");
            return s.charAt(i);
        }

        private void expect(char c) {
            if (peek() != c) throw new IllegalStateException("expected " + c + " at " + i);
            i++;
        }

        private boolean comma() {
            if (peek() != ',') return false;
            i++;
            return true;
        }

        private void value() {
            char c = peek();
            if (c == '{') {
                i++;
                if (peek() == '}') { i++; return; }
                do { string(); expect(':'); value(); } while (comma());
                expect('}');
            } else if (c == '[') {
                i++;
                if (peek() == ']') { i++; return; }
                do { value(); } while (comma());
                expect(']');
            } else if (c == '"') {
                string();
            } else if (s.startsWith("null", i) || s.startsWith("true", i)) {
                i += 4;
            } else if (s.startsWith("false", i)) {
                i += 5;
            } else {
                int start = i;
                while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
                if (start == i) throw new IllegalStateException("bad value at " + i);
            }
        }

        private void string() {
            expect('"');
            while (true) {
                if (i >= s.length()) throw new IllegalStateException("end of input in string");
                char c = s.charAt(i++);
                if (c == '"') return;
                if (c < 0x20) throw new IllegalStateException("raw control character in string");
                if (c == '\\') {
                    char e = s.charAt(i++);
                    if (e == 'u') { Integer.parseInt(s.substring(i, i + 4), 16); i += 4; }
                    else if ("\"\\/bfnrt".indexOf(e) < 0) throw new IllegalStateException("bad escape \\" + e);
                }
            }
        }
    }

    private static boolean payloadTests() {
        boolean good = true;
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><a>\u0391\u03b8\u03ae\u03bd\u03b1</a>";   // Greek, to catch charset bugs
        byte[] utf8 = xml.getBytes(StandardCharsets.UTF_8);

        good &= check("plain UTF-8 via XML declaration", MqPayload.of(utf8, "MQSTR", 819, 546).text.equals(xml));

        String greek = "\u0391\u039d\u0395\u039e\u0391\u03a1\u03a4\u0397\u03a3\u0399\u0391\u03a3 51";
        String gx = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s>" + greek + "</s>";
        MqPayload g1 = MqPayload.of(gx.getBytes(java.nio.charset.Charset.forName("ISO-8859-7")), "MQSTR", 813, 546);
        good &= check("UTF-8 declared but bytes are ISO-8859-7 (CCSID 813): Greek preserved", g1.text.equals(gx) && g1.charsetUsed.contains("MQ CCSID 813"));
        good &= check("real UTF-8 Greek with CCSID 813 stays UTF-8", MqPayload.of(gx.getBytes(StandardCharsets.UTF_8), "MQSTR", 813, 546).text.equals(gx));

        String latin = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><a>caf\u00e9</a>";
        good &= check("declared ISO-8859-1", MqPayload.of(latin.getBytes(StandardCharsets.ISO_8859_1), "MQSTR", 1208, 546).text.equals(latin));

        String noDecl = "<a>caf\u00e9</a>";
        good &= check("no declaration -> MQ CCSID 819", MqPayload.of(noDecl.getBytes(StandardCharsets.ISO_8859_1), "MQSTR", 819, 546).text.equals(noDecl));
        good &= check("no declaration -> MQ CCSID 1208", MqPayload.of(noDecl.getBytes(StandardCharsets.UTF_8), "MQSTR", 1208, 546).text.equals(noDecl));

        byte[] withBom = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, utf8);
        good &= check("UTF-8 BOM stripped", MqPayload.of(withBom, "MQSTR", 819, 546).text.equals(xml));

        for (boolean little : new boolean[]{true, false}) {                     // RFH2 header, both byte orders
            byte[] folder = "<mcd><Msd>jms_text</Msd></mcd> ".getBytes(StandardCharsets.US_ASCII);
            int structLen = 36 + 4 + folder.length;
            byte[] hdr = new byte[structLen];
            System.arraycopy("RFH ".getBytes(StandardCharsets.US_ASCII), 0, hdr, 0, 4);
            put(hdr, 4, 2, little); put(hdr, 8, structLen, little); put(hdr, 12, little ? 546 : 273, little);
            put(hdr, 16, 1208, little);
            System.arraycopy("MQSTR   ".getBytes(StandardCharsets.US_ASCII), 0, hdr, 20, 8);
            put(hdr, 28, 0, little); put(hdr, 32, 1208, little);
            put(hdr, 36, folder.length, little);
            System.arraycopy(folder, 0, hdr, 40, folder.length);
            MqPayload p = MqPayload.of(concat(hdr, utf8), "MQHRF2  ", 819, little ? 546 : 273);
            good &= check("RFH2 header stripped (" + (little ? "little" : "big") + "-endian)", p.text.equals(xml) && p.headerBytes == structLen);
        }
        try {
            EventMapper.setTargetZone("Europe/Athens");
            Mapping.Col dt = new Mapping.Col("X", "text", "x", "", "DATETIME", 0);
            good &= check("UTC timestamp converted to local zone",
                    EventMapper.convert(dt, "2026-10-20T11:58:09.160Z").toString().startsWith("2026-10-20 14:58:09.16"));
            good &= check("timestamp without offset kept as is",
                    EventMapper.convert(dt, "2026-10-20T14:58:09.160").toString().startsWith("2026-10-20 14:58:09.16"));
            EventMapper.setTargetZone(null);
        } catch (Exception e) { good &= check("timestamp conversion: " + e, false); }
        good &= check("root name sniff", "BatchJCCFTCardUpdate".equals(MqPayload.rootName("<?xml version=\"1.0\"?>\n<!-- c --><ns:BatchJCCFTCardUpdate xmlns:ns=\"x\"/>")));
        good &= check("garbage bytes do not throw", MqPayload.of(new byte[]{0, 1, 2, (byte) 0xFF}, "", 0, 0).text != null);
        return good;
    }

    private static boolean check(String name, boolean ok) {
        System.out.println((ok ? "OK   " : "FAIL ") + name);
        return ok;
    }

    private static void put(byte[] b, int o, int v, boolean little) {
        for (int i = 0; i < 4; i++) b[o + (little ? i : 3 - i)] = (byte) (v >>> (8 * i));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private SelfTest() {}
}
