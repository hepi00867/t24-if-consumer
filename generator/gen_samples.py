#!/usr/bin/env python3
"""
gen_samples.py - build synthetic sample event XML from the XSDs and validate them against the XSDs.

Used for offline testing of the consumer's parser/mapper (`run.bat selftest`) before real events are
available. Output: samples/<Event>.xml and samples/Batch<Event>.xml

Usage: python generator/gen_samples.py --xsd-dir schemas --out samples
"""
import argparse, glob, os, sys
from lxml import etree

sys.path.insert(0, os.path.dirname(__file__))
from xsd2ddl import Xsd, xs, local, is_unbounded, XS  # noqa

COMMON_NS = "http://www.temenos.com/T24/event/Common/EventCommon"


def value(typ, name, n):
    if typ == "decimal":
        return "4000123412341234" if "card" in name.lower() else "%d.50" % (100 + n)
    if typ in ("integer", "int", "long", "short"):
        return str(n)
    if typ == "date":
        return "2026-10-20"
    if typ == "dateTime":
        return "2026-10-20T10:30:00.123+03:00"
    if typ == "boolean":
        return "true"
    return ("%s-%d" % (name, n))[:40]


def attr_value(an, n):
    return {"index": str(n), "language": "EN"}.get(an, "v%d" % n)


def emit(schema, el, parent, n=1):
    """Append the XML for schema element `el` (1 or 2 copies if repeating) to `parent`."""
    copies = 2 if is_unbounded(el) else 1
    if el.get("ref"):
        el = schema.globals[local(el.get("ref"))]
    for i in range(1, copies + 1):
        idx = i
        tag = "{%s}%s" % (schema.tns, el.get("name"))
        node = etree.SubElement(parent, tag)
        ct = el.find(xs("complexType"))
        ctx = schema
        typ = el.get("type")
        if ct is None and typ:
            prefix = typ.split(":")[0] if ":" in typ else None
            ns = el.nsmap.get(prefix)
            if ns == XS:
                node.text = value(local(typ), el.get("name"), idx)
                continue
            ctx = schema.imported(ns)
            ct = ctx.types[local(typ)]
        if ct is None:
            node.text = value("string", el.get("name"), idx)
            continue
        sc = ct.find(xs("simpleContent"))
        if sc is not None:
            ext = sc.find(xs("extension"))
            node.text = value(local(ext.get("base")), el.get("name"), idx)
            for a in ext.findall(xs("attribute")):
                node.set(a.get("name"), attr_value(a.get("name"), idx))
            continue
        for a in ct.findall(xs("attribute")):
            node.set(a.get("name"), attr_value(a.get("name"), idx))
        for child in ct.find(xs("sequence")).findall(xs("element")):
            emit(ctx, child, node, idx)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--xsd-dir", default="schemas")
    ap.add_argument("--out", default="samples")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    files = sorted(glob.glob(os.path.join(a.xsd_dir, "**", "*.xsd"), recursive=True))
    parsed = {f: Xsd(f) for f in files}
    bad = 0
    for f, s in parsed.items():
        for name, e in s.globals.items():
            ct = e.find(xs("complexType"))
            if ct is None or ct.find(xs("sequence")) is None:
                continue
            first = ct.find(xs("sequence")).find(xs("element"))
            if first is None or first.get("ref") != "eventCommon":
                continue
            # single event
            holder = etree.Element("holder")
            emit(s, e, holder)
            ev = holder[0]
            tree = etree.ElementTree(ev)
            tree.write(os.path.join(a.out, name + ".xml"), pretty_print=True, xml_declaration=True, encoding="UTF-8")
            ok = etree.XMLSchema(etree.parse(f)).validate(ev)
            print("%-22s single : %s" % (name, "valid" if ok else "INVALID"))
            bad += 0 if ok else 1
            # batch wrapper, if any
            bf = [g for g, gs in parsed.items() if ("Batch" + name) in gs.globals]
            if bf:
                bs = parsed[bf[0]]
                batch = etree.Element("{%s}%s" % (bs.tns, "Batch" + name), nsmap={None: bs.tns})
                for _ in range(2):
                    h2 = etree.Element("holder")
                    emit(s, e, h2)
                    batch.append(h2[0])
                etree.ElementTree(batch).write(os.path.join(a.out, "Batch%s.xml" % name), pretty_print=True,
                                               xml_declaration=True, encoding="UTF-8")
                ok = etree.XMLSchema(etree.parse(bf[0])).validate(batch)
                print("%-22s batch  : %s" % (name, "valid" if ok else "INVALID"))
                bad += 0 if ok else 1
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
