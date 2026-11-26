package t24if;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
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
        System.out.println(fail == 0 ? "ALL SELFTESTS PASSED (" + ok + " files)" : fail + " FAILURE(S)");
        return fail == 0;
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
