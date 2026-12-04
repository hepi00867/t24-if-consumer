package t24if;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * XML text -> typed rows, driven entirely by Mapping (no per-event code).
 * Not thread safe (owns a DocumentBuilder): use one instance per worker thread.
 */
final class EventMapper {
    /** One row ready to bind to Table.insertSql. */
    static final class Row {
        final Mapping.Table table;
        final int evtSeq, seq;            // seq = 0 for main rows
        final Object[] values;            // java.lang.String / BigDecimal / java.sql.Date / Timestamp / Integer / null
        Row(Mapping.Table t, int evtSeq, int seq, Object[] values) { this.table = t; this.evtSeq = evtSeq; this.seq = seq; this.values = values; }
    }

    static final class Result {
        final List<Row> rows = new ArrayList<>();
        final Set<String> eventTypes = new LinkedHashSet<>();
        final List<String> eventNames = new ArrayList<>();   // event name per EVT_SEQ (index 0 = EVT_SEQ 1), used by the Router
        int events;
    }

    static final class MappingException extends Exception {
        private static final long serialVersionUID = 1L;
        MappingException(String m) { super(m); }
        MappingException(String m, Throwable c) { super(m, c); }
    }

    /** Zone that timestamps carrying a UTC offset (e.g. ...Z) are converted to. Timestamps without offset are kept as-is. */
    private static volatile ZoneId targetZone = ZoneId.systemDefault();

    static void setTargetZone(String zoneId) {
        targetZone = (zoneId == null || zoneId.trim().isEmpty()) ? ZoneId.systemDefault() : ZoneId.of(zoneId.trim());
    }

    private final Mapping mapping;
    private final DocumentBuilder builder;

    EventMapper(Mapping mapping) throws Exception {
        this.mapping = mapping;
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);   // no DTD/XXE
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        this.builder = f.newDocumentBuilder();
        this.builder.setErrorHandler(null);
    }

    Result map(long rawId, String xml) throws MappingException {
        Document doc;
        try {
            doc = builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new MappingException("XML not well-formed: " + e.getMessage(), e);
        }
        Element root = doc.getDocumentElement();
        List<Element> events = new ArrayList<>();
        String rn = root.getLocalName();
        if (mapping.byName.containsKey(rn)) {
            events.add(root);
        } else if (mapping.byBatchRoot.containsKey(rn)) {
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling())
                if (n instanceof Element && mapping.byName.containsKey(n.getLocalName())) events.add((Element) n);
        } else {
            findEvents(root, 0, events);     // unknown wrapper (e.g. an envelope): look a few levels down
        }
        if (events.isEmpty()) throw new MappingException("No known event element found (root element is '" + rn
                + "'). Known: " + mapping.byName.keySet());
        Result res = new Result();
        int evtSeq = 0;
        for (Element ev : events) {
            evtSeq++;
            Mapping.Event def = mapping.byName.get(ev.getLocalName());
            res.eventTypes.add(def.name);
            res.eventNames.add(def.name);
            res.events++;
            for (Mapping.Table t : def.all) {
                if (t.main) {
                    res.rows.add(new Row(t, evtSeq, 0, values(t, ev)));
                } else {
                    int seq = 0;
                    for (Element rowEl : select(ev, t.rowPath)) {
                        seq++;
                        res.rows.add(new Row(t, evtSeq, seq, values(t, rowEl)));
                    }
                }
            }
        }
        return res;
    }

    private void findEvents(Element e, int depth, List<Element> out) {
        if (depth > 4) return;
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element)) continue;
            if (mapping.byName.containsKey(n.getLocalName())) out.add((Element) n);
            else findEvents((Element) n, depth + 1, out);
        }
    }

    // ------------------------------------------------------------------ column values
    private Object[] values(Mapping.Table t, Element ctx) throws MappingException {
        Object[] v = new Object[t.cols.size()];
        for (int i = 0; i < v.length; i++) {
            Mapping.Col c = t.cols.get(i);
            List<Element> hit = select(ctx, c.path);
            String s = null;
            if (!hit.isEmpty()) {
                Element el = hit.get(0);
                if ("attr".equals(c.source)) s = el.hasAttribute(c.attr) ? el.getAttribute(c.attr) : null;
                else if ("pos".equals(c.source)) s = String.valueOf(position(el));
                else s = el.getTextContent();
            }
            if (s != null) { s = s.trim(); if (s.isEmpty()) s = null; }
            try {
                v[i] = convert(c, s);
            } catch (MappingException e) {
                throw e;
            } catch (Exception e) {
                throw new MappingException("Column " + t.name + "." + c.name + " (" + c.type + "): cannot convert '" + s + "' - " + e, e);
            }
        }
        return v;
    }

    /**
     * 1-based position of the element among its siblings of the same name: source="pos" in the mapping, generated for
     * a repeating parent WITHOUT an index attribute (e.g. entrybalance of JCCCardAccounting), so a nested row keeps
     * the link to its parent occurrence. T24 multi-value groups carry index="n" and use source="attr" instead.
     */
    static int position(Element el) {
        int n = 1;
        for (Node p = el.getPreviousSibling(); p != null; p = p.getPreviousSibling())
            if (p instanceof Element && el.getLocalName().equals(p.getLocalName())
                    && java.util.Objects.equals(el.getNamespaceURI(), p.getNamespaceURI())) n++;
        return n;
    }

    static Object convert(Mapping.Col c, String s) throws MappingException {
        if (s == null) return null;
        switch (c.type) {
            case "STRING":
                if (s.length() > c.length)
                    throw new MappingException("Column " + c.name + ": value length " + s.length() + " exceeds " + c.length
                            + " (ALTER the column or re-run the generator with a bigger --string-len)");
                return s;
            case "NUMBER": case "INTEGER":
                return new BigDecimal(s);
            case "DATE":
                return java.sql.Date.valueOf(LocalDate.parse(s.substring(0, Math.min(10, s.length()))));
            case "DATETIME":
                try { return Timestamp.valueOf(OffsetDateTime.parse(s).atZoneSameInstant(targetZone).toLocalDateTime()); }
                catch (java.time.format.DateTimeParseException e) { return Timestamp.valueOf(LocalDateTime.parse(s)); }
            case "BOOLEAN":
                return ("true".equalsIgnoreCase(s) || "1".equals(s)) ? Integer.valueOf(1) : Integer.valueOf(0);
            default:
                return s;
        }
    }

    // ------------------------------------------------------------------ mini path navigation: "a/b", ".", ".."
    static List<Element> select(Element ctx, String path) {
        List<Element> cur = new ArrayList<>();
        cur.add(ctx);
        if (path == null || path.isEmpty() || path.equals(".")) return cur;
        for (String seg : path.split("/")) {
            if (seg.equals(".")) continue;
            List<Element> next = new ArrayList<>();
            for (Element e : cur) {
                if (seg.equals("..")) {
                    Node p = e.getParentNode();
                    if (p instanceof Element && !next.contains(p)) next.add((Element) p);
                } else {
                    for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
                        if (n instanceof Element && seg.equals(n.getLocalName())) next.add((Element) n);
                }
            }
            cur = next;
        }
        return cur;
    }
}
