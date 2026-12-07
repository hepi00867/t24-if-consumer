#!/usr/bin/env python3
"""
xsd2ddl.py - generate Oracle DDL + consumer mapping from Temenos T24 IF event XSDs.

Outputs (into --out-dir, default current dir):
  sql/10_event_tables.sql       CREATE TABLE ... for every event (main table + child tables)
  sql/90_drop_event_tables.sql  DROP statements (UAT convenience)
  config/event-mapping.xml      metadata the Java consumer uses to load the tables (no per-event code)
  docs/data-dictionary.md       table / column / XML path / T24 source field

  sql/11_add_event_<Event>.sql  with --new-events <Event>: only that event's tables, for a database that already
                                has the others (handover section 6: never run 10_event_tables.sql again on data)

Usage:  python generator/xsd2ddl.py --xsd-dir schemas [--string-len 1000] [--new-events JCCCardAccounting]
Re-run whenever an XSD changes. Requires: python3 + lxml (pip install lxml).
Every XSD must find its imports next to it (each schemas/ folder carries its own Common-EventCommon.xsd etc.).
"""
import argparse, glob, os, re, sys, datetime
from lxml import etree

XS = "http://www.w3.org/2001/XMLSchema"
def xs(t): return "{%s}%s" % (XS, t)

# Oracle reserved words that could plausibly appear as column names
RESERVED = set("""ACCESS ADD ALL ALTER AND ANY AS ASC AUDIT BETWEEN BY CHAR CHECK CLUSTER COLUMN COMMENT COMPRESS
CONNECT CREATE CURRENT DATE DECIMAL DEFAULT DELETE DESC DISTINCT DROP ELSE EXCLUSIVE EXISTS FILE FLOAT FOR FROM
GRANT GROUP HAVING IDENTIFIED IMMEDIATE IN INCREMENT INDEX INITIAL INSERT INTEGER INTERSECT INTO IS LEVEL LIKE LOCK
LONG MAXEXTENTS MINUS MLSLABEL MODE MODIFY NOAUDIT NOCOMPRESS NOT NOWAIT NULL NUMBER OF OFFLINE ON ONLINE OPTION OR
ORDER PCTFREE PRIOR PUBLIC RAW RENAME RESOURCE REVOKE ROW ROWID ROWNUM ROWS SELECT SESSION SET SHARE SIZE SMALLINT
START SUCCESSFUL SYNONYM SYSDATE TABLE THEN TO TRIGGER UID UNION UNIQUE UPDATE USER VALIDATE VALUES VARCHAR VARCHAR2
VIEW WHENEVER WHERE WITH""".split())


def snake(name):
    s = re.sub(r'([a-z0-9])([A-Z])', r'\1_\2', name)
    s = re.sub(r'([A-Z]+)([A-Z][a-z])', r'\1_\2', s)
    return s.upper()


def safe(col):
    return col + "_" if col in RESERVED else col


def local(qn):
    return qn.split(":")[-1] if qn else qn


# ----------------------------------------------------------------------------------------------
class Xsd:
    def __init__(self, path):
        self.path = path
        self.root = etree.parse(path).getroot()
        self.tns = self.root.get("targetNamespace")
        self.globals = {e.get("name"): e for e in self.root.findall(xs("element"))}
        self.types = {t.get("name"): t for t in self.root.findall(xs("complexType"))}
        self.imports = {i.get("namespace"): i.get("schemaLocation") for i in self.root.findall(xs("import"))}
        self._cache = {}

    def imported(self, ns):
        loc = self.imports.get(ns)
        if not loc:
            raise SystemExit("%s: no import for namespace %s" % (self.path, ns))
        p = os.path.join(os.path.dirname(self.path), loc)
        if p not in self._cache:
            self._cache[p] = Xsd(p)
        return self._cache[p]


class Node:
    """One element on the path from the event root down to a value."""
    def __init__(self, name, unbounded):
        self.name, self.unbounded = name, unbounded
        self.attrs = []          # [(attrName, xsdType)]
        self.type = None         # xsd base type (value nodes only)
        self.t24 = None          # "APPLICATION: FIELD"


class Leaf:
    def __init__(self, chain):   # chain: [Node...]; last one is the value node
        self.chain = chain

    @property
    def node(self):
        return self.chain[-1]


def is_unbounded(el):
    m = el.get("maxOccurs", "1")
    return m == "unbounded" or (m.isdigit() and int(m) > 1)


def t24src(el):
    a = el.find(".//t24source")
    return "%s: %s" % (a.get("application"), a.get("field")) if a is not None else None


def attrs_of(parent):
    return [(a.get("name"), local(a.get("type", "xsd:string"))) for a in parent.findall(xs("attribute"))]


def walk(schema, el, chain):
    """Yield a Leaf for every value-bearing element at or below `el`."""
    unb = is_unbounded(el)
    if el.get("ref"):
        el = schema.globals[local(el.get("ref"))]
    node = Node(el.get("name"), unb)
    node.t24 = t24src(el)
    ct = el.find(xs("complexType"))
    ctx = schema
    typ = el.get("type")
    if ct is None and typ:
        prefix = typ.split(":")[0] if ":" in typ else None
        ns = el.nsmap.get(prefix)
        if ns == XS:
            node.type = local(typ)
            yield Leaf(chain + [node])
            return
        ctx = schema.imported(ns)             # complex type in an imported schema (EventCommon)
        ct = ctx.types[local(typ)]
    if ct is None:
        node.type = "string"
        yield Leaf(chain + [node])
        return
    sc = ct.find(xs("simpleContent"))
    if sc is not None:
        ext = sc.find(xs("extension"))
        node.type = local(ext.get("base"))
        node.attrs = attrs_of(ext)
        yield Leaf(chain + [node])
        return
    node.attrs = attrs_of(ct)
    for child in ct.find(xs("sequence")).findall(xs("element")):
        yield from walk(ctx, child, chain + [node])


# ----------------------------------------------------------------------------------------------
class Col:
    def __init__(self, name, source, path, attr, typ, comment):
        self.name, self.source, self.path, self.attr, self.typ, self.comment = name, source, path, attr, typ, comment


class Table:
    def __init__(self, name, row_path, main):
        self.name, self.row_path, self.main = name, row_path, main
        self.cols = []
        self.parent = None
        self._attr_seen = set()

    def add_attr(self, node, attr, attr_type, rel):
        """Attribute column (e.g. multi-value index); several leaves of one group share it, so add once."""
        key = (rel, attr)
        if key not in self._attr_seen:
            self._attr_seen.add(key)
            self.add(Col(attr_col(node, attr), "attr", rel, attr, map_type(attr_type), None))

    def add_pos(self, node, rel):
        """Position column for an outer repeating element WITHOUT an index attribute (e.g. entrybalance in
        JCCCardAccounting): which occurrence (1..n) of it a row belongs to. Without it, the rows of a nested repeat
        could not be told apart by their parent. T24 multi-value groups carry index="n" and get an _IDX column."""
        key = (rel, "#pos")
        if key not in self._attr_seen:
            self._attr_seen.add(key)
            self.add(Col(safe(snake(node.name) + "_POS"), "pos", rel, "", "INTEGER",
                         "Position (1..n) of the enclosing %s element" % node.name))

    def add(self, col):
        names = {c.name for c in self.cols}
        base, i = col.name, 2
        while col.name in names:
            col.name = "%s_%d" % (base, i)
            i += 1
        self.cols.append(col)


class Event:
    def __init__(self, name, ns, batch_root):
        self.name, self.ns, self.batch_root = name, ns, batch_root
        self.tables = []


def map_type(t):
    return {"string": "STRING", "decimal": "NUMBER", "integer": "INTEGER", "int": "INTEGER", "long": "INTEGER",
            "short": "INTEGER", "date": "DATE", "dateTime": "DATETIME", "boolean": "BOOLEAN"}.get(t, "STRING")


def attr_col(node, attr):
    a = "IDX" if attr == "index" else snake(attr)
    return safe("%s_%s" % (snake(node.name), a))


def value_col_name(leaf, prefix_ec):
    n = "T24_ID" if leaf.node.name == "id" else snake(leaf.node.name)
    return safe(("EC_" if prefix_ec else "") + n)


def build_event(schema, ev_el, batch_names):
    name = ev_el.get("name")
    ev = Event(name, schema.tns, "Batch" + name if ("Batch" + name) in batch_names else None)
    main = Table("EV_" + name.upper(), "", True)
    ev.tables.append(main)
    leaves = []
    for child in ev_el.find(xs("complexType")).find(xs("sequence")).findall(xs("element")):
        leaves.extend(walk(schema, child, []))
    children = {}   # row_path -> (row node, [leaves], k)
    for lf in leaves:
        chain = lf.chain
        names = [n.name for n in chain]
        unb = [i for i, n in enumerate(chain) if n.unbounded]
        ec = chain[0].name == "eventCommon"
        if not unb:
            main.add(Col(value_col_name(lf, ec), "text", "/".join(names), "", map_type(lf.node.type), lf.node.t24))
            for j, n in enumerate(chain):
                for (an, at) in n.attrs:
                    main.add_attr(n, an, at, "/".join(names[:j + 1]))
        else:
            k = unb[-1]     # deepest repeating node = the row; outer repeats (multi-value group index) become columns
            children.setdefault("/".join(names[:k + 1]), (chain[k], [], k))[1].append(lf)
    for rp, (rownode, lfs, k) in children.items():
        suffix = snake(lfs[0].node.name) if len(lfs) == 1 else snake(rownode.name)
        t = Table("EV_%s_%s" % (name.upper(), suffix), rp, False)
        t.parent = main
        for lf in lfs:
            chain = lf.chain
            names = [n.name for n in chain]
            for j, n in enumerate(chain):
                if j < k:
                    rel = "/".join([".."] * (k - j))
                elif j == k:
                    rel = "."
                else:
                    rel = "/".join(names[k + 1:j + 1])
                if j < k and n.unbounded and not any(an == "index" for (an, at) in n.attrs):
                    t.add_pos(n, rel)
                for (an, at) in n.attrs:
                    t.add_attr(n, an, at, rel)
            leaf_rel = "." if len(chain) - 1 == k else "/".join(names[k + 1:])
            t.add(Col(value_col_name(lf, chain[0].name == "eventCommon"), "text", leaf_rel, "",
                      map_type(lf.node.type), lf.node.t24))
        ev.tables.append(t)
    return ev


def discover(xsd_dir):
    files = sorted(glob.glob(os.path.join(xsd_dir, "**", "*.xsd"), recursive=True))
    batch_names, events = set(), {}
    parsed = [Xsd(f) for f in files]
    for s in parsed:
        batch_names.update(n for n in s.globals if n.startswith("Batch"))
    for s in parsed:
        for n, e in s.globals.items():
            ct = e.find(xs("complexType"))
            if ct is None or ct.find(xs("sequence")) is None:
                continue
            first = ct.find(xs("sequence")).find(xs("element"))
            if first is not None and first.get("ref") == "eventCommon" and n not in events:
                events[n] = (s, e)
    return [build_event(s, e, batch_names) for n, (s, e) in sorted(events.items())]


# ----------------------------------------------------------------------------------------------
def sql_type(c, strlen):
    return {"STRING": "VARCHAR2(%d CHAR)" % strlen, "NUMBER": "NUMBER", "INTEGER": "NUMBER(38)",
            "DATE": "DATE", "DATETIME": "TIMESTAMP(3)", "BOOLEAN": "NUMBER(1)"}[c.typ]


def esc(s):
    return s.replace("'", "''")


def event_ddl(ev, strlen, long_names):
    """The CREATE TABLE / INDEX / COMMENT statements of one event."""
    L = ["-- " + "=" * 100,
         "-- Event %s   (namespace %s)" % (ev.name, ev.ns),
         "-- " + "=" * 100]
    for t in ev.tables:
        if len(t.name) > 30:
            long_names.append(t.name)
        cols = ["  RAW_ID    NUMBER      NOT NULL",
                "  EVT_SEQ   NUMBER(10)  NOT NULL"]
        if t.main:
            cols.append("  LOADED_AT TIMESTAMP(3) DEFAULT SYSTIMESTAMP NOT NULL")
        else:
            cols.append("  SEQ       NUMBER(10)  NOT NULL")
        cols += ["  %-32s %s" % (c.name, sql_type(c, strlen)) for c in t.cols]
        cons = ["  CONSTRAINT PK_%s PRIMARY KEY (%s)" % (t.name, "RAW_ID, EVT_SEQ" + ("" if t.main else ", SEQ"))]
        if not t.main:
            cons.append("  CONSTRAINT FK_%s FOREIGN KEY (RAW_ID, EVT_SEQ) REFERENCES %s (RAW_ID, EVT_SEQ) ON DELETE CASCADE"
                        % (t.name, t.parent.name))
        L.append("CREATE TABLE %s (" % t.name)
        L.append(",\n".join(cols + cons))
        L.append(");")
        L.append("")
    main = ev.tables[0]
    if any(c.name == "T24_ID" for c in main.cols):   # an event without an <id> element (e.g. JCCCardAccounting) has none
        L.append("CREATE INDEX IX_%s_T24ID ON %s (T24_ID);" % (main.name, main.name))
        L.append("")
    L.append("COMMENT ON TABLE %s IS 'T24 IF event %s (one row per event)';" % (main.name, ev.name))
    for t in ev.tables[1:]:
        L.append("COMMENT ON TABLE %s IS 'Repeating values of event %s: %s';" % (t.name, ev.name, t.row_path))
    for t in ev.tables:
        for c in t.cols:
            if c.comment:
                L.append("COMMENT ON COLUMN %s.%s IS '%s';" % (t.name, c.name, esc(c.comment)))
    L.append("")
    return L


def write_ddl(events, out, strlen, new_events=()):
    L = ["-- GENERATED by generator/xsd2ddl.py on %s - do not edit by hand; re-run the generator instead." %
         datetime.date.today().isoformat(),
         "-- Run as the application schema user (T24_IF) AFTER sql/00_raw_tables.sql.", ""]
    D = ["-- GENERATED. Drops all typed event tables (children first). UAT use only!", ""]
    long_names = []
    for ev in events:
        L += event_ddl(ev, strlen, long_names)
        for t in reversed(ev.tables):
            D.append("DROP TABLE %s PURGE;" % t.name)
    with open(os.path.join(out, "sql", "10_event_tables.sql"), "w", encoding="utf-8") as f:
        f.write("\n".join(L) + "\n")
    with open(os.path.join(out, "sql", "90_drop_event_tables.sql"), "w", encoding="utf-8") as f:
        f.write("\n".join(D) + "\n")
    # A new event on a database that already holds data: only its own CREATE statements (handover section 6:
    # "Do not run the generated CREATE TABLE script again").
    known = {ev.name: ev for ev in events}
    for name in new_events:
        if name not in known:
            sys.exit("--new-events: no event %s in the XSDs (found: %s)" % (name, ", ".join(sorted(known))))
        A = ["-- GENERATED by generator/xsd2ddl.py on %s - do not edit by hand; re-run the generator instead." %
             datetime.date.today().isoformat(),
             "-- New event %s on a T24_IF schema that already has the other event tables (handover section 6:" % name,
             "-- never run 10_event_tables.sql again on tables that hold data). Run ONCE as T24_IF, BEFORE the consumer",
             "-- runs with the config/event-mapping.xml that contains the event. A fresh install gets these tables from",
             "-- 10_event_tables.sql and must not run this script.", ""]
        A += event_ddl(known[name], strlen, [])
        path = os.path.join(out, "sql", "11_add_event_%s.sql" % name)
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(A) + "\n")
        print("wrote " + path)
    if long_names:
        print("NOTE: %d identifiers are longer than 30 chars (needs Oracle >= 12.2 and COMPATIBLE >= 12.2), e.g. %s"
              % (len(long_names), long_names[0]))


def write_mapping(events, out, strlen):
    root = etree.Element("mapping", generated=datetime.datetime.now().isoformat(timespec="seconds"))
    for ev in events:
        e = etree.SubElement(root, "event", name=ev.name, namespace=ev.ns, batchRoot=ev.batch_root or "")
        for t in ev.tables:
            te = etree.SubElement(e, "table", name=t.name, main=str(t.main).lower(), rowPath=t.row_path)
            for c in t.cols:
                etree.SubElement(te, "col", name=c.name, source=c.source, path=c.path, attr=c.attr,
                                 type=c.typ, length=str(strlen) if c.typ == "STRING" else "0")
    etree.ElementTree(root).write(os.path.join(out, "config", "event-mapping.xml"),
                                  pretty_print=True, xml_declaration=True, encoding="UTF-8")


def write_dictionary(events, out):
    L = ["# Data dictionary (generated)", ""]
    for ev in events:
        L += ["## %s" % ev.name, "", "Namespace: `%s`  " % ev.ns,
              "Batch wrapper element: `%s`" % (ev.batch_root or "-"), ""]
        for t in ev.tables:
            L += ["### %s" % t.name, "",
                  "Main table - one row per event. Key: (RAW_ID, EVT_SEQ)." if t.main else
                  "Child table - one row per `%s`. Key: (RAW_ID, EVT_SEQ, SEQ)." % t.row_path, "",
                  "| Column | Type | XML source (relative to row element) | T24 field |", "|---|---|---|---|"]
            for c in t.cols:
                src = "`%s`" % (c.path + ("/@" + c.attr if c.source == "attr" else ""))
                if c.source == "pos":
                    src = "position of `%s` among its siblings" % c.path
                L.append("| %s | %s | %s | %s |" % (c.name, c.typ, src, c.comment or ""))
            L.append("")
    with open(os.path.join(out, "docs", "data-dictionary.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(L))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--xsd-dir", default="schemas")
    ap.add_argument("--out-dir", default=".")
    ap.add_argument("--string-len", type=int, default=1000, help="VARCHAR2 length (CHAR semantics) for xsd:string")
    ap.add_argument("--new-events", default="",
                    help="comma list of events new to an existing database: also write sql/11_add_event_<Event>.sql")
    a = ap.parse_args()
    events = discover(a.xsd_dir)
    if not events:
        sys.exit("no events found under " + a.xsd_dir)
    for d in ("sql", "config", "docs"):
        os.makedirs(os.path.join(a.out_dir, d), exist_ok=True)
    write_ddl(events, a.out_dir, a.string_len, [n.strip() for n in a.new_events.split(",") if n.strip()])
    write_mapping(events, a.out_dir, a.string_len)
    write_dictionary(events, a.out_dir)
    for ev in events:
        print("%-20s -> %s" % (ev.name, ", ".join("%s(%d)" % (t.name, len(t.cols)) for t in ev.tables)))


if __name__ == "__main__":
    main()
