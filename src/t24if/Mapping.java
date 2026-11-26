package t24if;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** In-memory form of config/event-mapping.xml (generated from the XSDs by generator/xsd2ddl.py). */
final class Mapping {
    static final class Col {
        final String name, source, path, attr, type;
        final int length;
        Col(String name, String source, String path, String attr, String type, int length) {
            this.name = name; this.source = source; this.path = path; this.attr = attr; this.type = type; this.length = length;
        }
    }

    static final class Table {
        final String name, rowPath;
        final boolean main;
        final List<Col> cols = new ArrayList<>();
        String insertSql;
        Table(String name, String rowPath, boolean main) { this.name = name; this.rowPath = rowPath; this.main = main; }
    }

    static final class Event {
        final String name, namespace, batchRoot;
        Table main;
        final List<Table> all = new ArrayList<>();
        Event(String name, String namespace, String batchRoot) { this.name = name; this.namespace = namespace; this.batchRoot = batchRoot; }
    }

    final Map<String, Event> byName = new LinkedHashMap<>();       // event element local name -> event
    final Map<String, Event> byBatchRoot = new LinkedHashMap<>();  // batch wrapper local name -> event

    static Mapping load(String file) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Element root = f.newDocumentBuilder().parse(new File(file)).getDocumentElement();
        Mapping m = new Mapping();
        NodeList events = root.getElementsByTagName("event");
        for (int i = 0; i < events.getLength(); i++) {
            Element ee = (Element) events.item(i);
            String br = ee.getAttribute("batchRoot");
            Event ev = new Event(ee.getAttribute("name"), ee.getAttribute("namespace"), br.isEmpty() ? null : br);
            NodeList tables = ee.getElementsByTagName("table");
            for (int j = 0; j < tables.getLength(); j++) {
                Element te = (Element) tables.item(j);
                Table t = new Table(te.getAttribute("name"), te.getAttribute("rowPath"), Boolean.parseBoolean(te.getAttribute("main")));
                NodeList cols = te.getElementsByTagName("col");
                for (int k = 0; k < cols.getLength(); k++) {
                    Element ce = (Element) cols.item(k);
                    t.cols.add(new Col(ce.getAttribute("name"), ce.getAttribute("source"), ce.getAttribute("path"),
                                       ce.getAttribute("attr"), ce.getAttribute("type"),
                                       Integer.parseInt(ce.getAttribute("length"))));
                }
                t.insertSql = buildInsert(t);
                ev.all.add(t);
                if (t.main) ev.main = t;
            }
            m.byName.put(ev.name, ev);
            if (ev.batchRoot != null) m.byBatchRoot.put(ev.batchRoot, ev);
        }
        if (m.byName.isEmpty()) throw new IllegalStateException("No <event> found in " + file);
        return m;
    }

    private static String buildInsert(Table t) {
        StringBuilder cols = new StringBuilder("RAW_ID, EVT_SEQ");
        StringBuilder qs = new StringBuilder("?, ?");
        if (!t.main) { cols.append(", SEQ"); qs.append(", ?"); }
        for (Col c : t.cols) { cols.append(", ").append(c.name); qs.append(", ?"); }
        return "INSERT INTO " + t.name + " (" + cols + ") VALUES (" + qs + ")";
    }
}
