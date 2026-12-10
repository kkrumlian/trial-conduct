"""Build a data bundle for one new study, for the app's "New study" screen. The app runs this as a subprocess.

It uses the importers in the core (CDISC USDM, OpenStudyBuilder, CDISC ODM) unchanged, so a study made here is the
same graph the command-line loaders make. It writes:
  --out     the bundle (the same format as core/loaders/export_bundle.py) for the app to load
  --report  a JSON report: the studies found, what each has and lacks (the day-0 visit, windows, arms, epochs),
            record counts and the importers' notes; the app shows it before and after loading
Design gaps can be filled in with --patch (the app's gaps screen writes it), and a study with no file at all can be
typed in with --manual; both are JSON, described in apply_patch() and build_manual().
--amend builds a draft protocol amendment instead (Amendment What-If): it reads the study's bundle (--base) and a
delta (core/amendments/delta.schema.json), and writes a delta bundle that layers the new version on the study's
bundle, with the sandbox's forward and hindsight stages (see core/loaders/amend.py).

Usage:
  python3 import_study.py --core ../core --in auto=study.xml --out bundle.json.gz --report report.json [--patch gaps.json]
  python3 import_study.py --core ../core --in osb=Study_000017 ...      (OpenStudyBuilder: OSB_API_URL, OSB_TOKEN)
  python3 import_study.py --core ../core --manual study.json ...
  python3 import_study.py --core ../core --amend delta.json --base study-bundle.json.gz --out delta-bundle.json.gz --report report.json
Exit status 0 with ok=true in the report, or 2 with ok=false and an error in the report.
"""
import argparse, datetime, gzip, io, json, contextlib, os, sys, time, traceback
import xml.etree.ElementTree as ET
from pathlib import Path

ap = argparse.ArgumentParser()
ap.add_argument("--core", required=True, help="the trial-conduct-core folder")
ap.add_argument("--in", dest="inputs", action="append", default=[], metavar="FORMAT=PATH")
ap.add_argument("--manual", help="a study typed in by hand (JSON)")
ap.add_argument("--patch", help="design gaps filled in on the gaps screen (JSON)")
ap.add_argument("--out", required=True)
ap.add_argument("--report", required=True)
ap.add_argument("--amend", help="a draft protocol amendment (delta JSON) to apply to --base")
ap.add_argument("--base", help="with --amend: the study's data bundle (.json.gz)")
ap.add_argument("--usdm-out", help="also save the design as USDM 4 JSON here (used for studies typed in by hand)")
a = ap.parse_args()

CORE = Path(a.core).resolve()
sys.path.insert(0, str(CORE)); sys.path.insert(0, str(CORE / "loaders"))

report = {"ok": False, "inputs": [], "studies": [], "notes": [], "counts": {}, "sourceFiles": []}


def done(code):
    Path(a.report).write_text(json.dumps(report, indent=1, default=str))
    sys.exit(code)


try:
    from rdflib import Literal, URIRef
    from rdflib.namespace import RDF, XSD
    from common import Builder, CT, iri, compute_study_days
    import formats
    # graph_writer imports cypher/owl_to_cypher.py, which regenerates the files in core/cypher as a side effect. Keep
    # the core read-only here (it may be owned by another user in the container): those writes are skipped.
    _write_text = Path.write_text
    Path.write_text = lambda self, *x, **k: None if str(self.resolve()).startswith(str(CORE / "cypher")) else _write_text(self, *x, **k)
    try:
        with contextlib.redirect_stdout(io.StringIO()):   # and it prints a summary
            import graph_writer
    finally:
        Path.write_text = _write_text
except Exception as e:  # missing Python packages, or the core isn't where --core says
    report["error"] = f"The importers could not start: {type(e).__name__}: {e}"
    done(2)

T = lambda v: Literal(True, datatype=XSD.boolean)


if a.amend:
    try:
        t0 = time.time()
        import amend
        delta = json.loads(Path(a.amend).read_text())
        if not a.base:
            raise ValueError("--amend needs --base, the study's bundle")
        steps, rebind, rep = amend.apply(amend.Bundle.read(a.base), delta)
        db = amend.delta_bundle(steps, rebind, delta, rep)
        with gzip.open(a.out, "wt", encoding="utf-8") as fh:
            json.dump(db, fh, separators=(",", ":"))
        report.update({"ok": True, "amendment": rep, "counts": db["counts"], "seconds": round(time.time() - t0, 1)})
        report["notes"] += rep["notes"]
        done(0)
    except SystemExit:
        raise
    except Exception as e:
        report["error"] = str(e) or type(e).__name__
        report["trace"] = traceback.format_exc(limit=6)
        done(2)


def visits_of(g, sid):
    """(version id, PlannedVisit IRI, oid) for every planned visit of the study, through its protocol versions."""
    s = iri(f"STUDY|{sid}")
    out = []
    for pv in g.objects(s, CT.hasProtocolVersion):
        ver = str(g.value(pv, CT.versionId) or "")
        for v in g.subjects(CT.inProtocolVersion, pv):
            if (v, RDF.type, CT.PlannedVisit) in g:
                out.append((ver, v, str(g.value(v, CT.oid) or "")))
    return out


def apply_patch(b, patch):
    """Fill design gaps for one study. patch = {
         "studyId": "...",                       required
         "anchor": "SE.BL",                       the day-0 visit (visit OID)
         "windows": {"SE.W4": {"day": 28, "before": 3, "after": 3}, ...}   days from the day-0 visit
         "arms":   [{"oid": "ARM.A", "name": "Drug A"}, ...],
         "epochs": [{"oid": "EP.TRT", "name": "Treatment"}, ...],
         "visitEpochs": {"SE.W4": "EP.TRT", ...} }
       Visits are matched by OID in every protocol version of the study. Returns notes."""
    g, notes = b.g, []
    sid = patch["studyId"]
    s = iri(f"STUDY|{sid}")
    if (s, RDF.type, CT.Study) not in g:
        raise ValueError(f"the patch is for study {sid}, which this import doesn't contain")
    vis = visits_of(g, sid)
    by_oid = {}
    for ver, v, oid in vis:
        by_oid.setdefault(oid, []).append((ver, v))
    for arm in patch.get("arms") or []:
        if arm.get("oid"):
            b.link(s, "hasArm", b.node("Arm", f"ARM|{sid}|{arm['oid']}", oid=arm["oid"], name=arm.get("name") or arm["oid"]))
    for ep in patch.get("epochs") or []:
        if ep.get("oid"):
            b.link(s, "hasEpoch", b.node("Epoch", f"EP|{sid}|{ep['oid']}", oid=ep["oid"], name=ep.get("name") or ep["oid"]))
    for oid, ep in (patch.get("visitEpochs") or {}).items():
        if not ep:
            continue
        if oid not in by_oid:
            notes.append(f"visit {oid} is not in {sid}; its epoch was not set"); continue
        for _, v in by_oid[oid]:
            for old in list(g.objects(v, CT.inEpoch)):
                g.remove((v, CT.inEpoch, old))
            b.link(v, "inEpoch", iri(f"EP|{sid}|{ep}"))
    anchor = patch.get("anchor")
    if anchor:
        if anchor not in by_oid:
            raise ValueError(f"day-0 visit {anchor} is not a visit of {sid}")
        for _, v, _ in vis:
            g.remove((v, CT.isAnchor, None))
        for _, v in by_oid[anchor]:
            g.set((v, CT.isAnchor, T(True)))
    for oid, w in (patch.get("windows") or {}).items():
        if w is None or w.get("day") in (None, ""):
            continue
        if oid not in by_oid:
            notes.append(f"visit {oid} is not in {sid}; its window was not set"); continue
        day, before, after = int(w["day"]), int(w.get("before") or 0), int(w.get("after") or 0)
        for ver, v in by_oid[oid]:
            ref = next((x for vv, x, o in vis if vv == ver and (x, CT.isAnchor, T(True)) in g), None)
            if ref is None:
                notes.append(f"visit {oid} ({ver}): no day-0 visit in this protocol version, so its window was not set"); continue
            tc = b.node("TimingConstraint", f"TC|{sid}|{ver}|{oid}", source="gaps screen", targetOffsetDays=day,
                        earliestOffsetDays=day - before, latestOffsetDays=day + after)
            for p in (CT.constrains, CT.relativeTo):
                g.remove((tc, p, None))
            b.link(tc, "constrains", v)
            b.link(tc, "relativeTo", ref)
    return notes


def build_manual(b, m):
    """A study typed in by hand. m = {"studyId", "title", "version" (default v1), "arms": [...], "epochs": [...],
       "visits": [{"oid", "name", "epoch", "day", "before", "after"}], "anchor": visit OID}. Forms and items come later,
       with the study's first ODM data."""
    sid = (m.get("studyId") or "").strip()
    if not sid:
        raise ValueError("a study ID is required")
    ver = (m.get("version") or "v1").strip()
    s = b.node("Study", f"STUDY|{sid}", source="typed in", studyId=sid, title=m.get("title") or None)
    pv = b.node("ProtocolVersion", f"PV|{sid}|{ver}", source="typed in", versionId=ver, name=m.get("versionName") or ver)
    b.link(s, "hasProtocolVersion", pv)
    for i, v in enumerate(m.get("visits") or []):
        if not v.get("oid"):
            raise ValueError(f"visit {i + 1} has no ID")
        x = b.node("PlannedVisit", f"VIS|{sid}|{ver}|{v['oid']}", source="typed in", oid=v["oid"], name=v.get("name") or v["oid"],
                   orderNumber=i + 1, repeating=False, visitType=CT.VisitScheduled)
        b.link(x, "inProtocolVersion", pv)
    return apply_patch(b, {"studyId": sid, "anchor": m.get("anchor"), "arms": m.get("arms"), "epochs": m.get("epochs"),
                           "visitEpochs": {v["oid"]: v.get("epoch") for v in m.get("visits") or []},
                           "windows": {v["oid"]: v for v in m.get("visits") or [] if v.get("day") not in (None, "")}})


def describe(g, sid):
    """What the study has and what it lacks, for the report and the gaps screen."""
    s = iri(f"STUDY|{sid}")
    vis = visits_of(g, sid)
    visits, anchors = {}, set()
    for ver, v, oid in vis:
        x = visits.setdefault(oid, {"oid": oid, "name": str(g.value(v, CT.name) or oid), "versions": [], "order": None,
                                    "epoch": None, "window": None, "anchor": False})
        x["versions"].append(ver)
        o = g.value(v, CT.orderNumber)
        if o is not None and x["order"] is None:
            x["order"] = int(o)
        ep = g.value(v, CT.inEpoch)
        if ep is not None:
            x["epoch"] = str(g.value(ep, CT.oid) or "")
        if (v, CT.isAnchor, T(True)) in g:
            x["anchor"] = True; anchors.add(oid)
        tc = g.value(None, CT.constrains, v)
        if tc is not None and x["window"] is None:
            t, lo, hi = g.value(tc, CT.targetOffsetDays), g.value(tc, CT.earliestOffsetDays), g.value(tc, CT.latestOffsetDays)
            if t is not None:
                t, lo, hi = float(t), float(lo if lo is not None else t), float(hi if hi is not None else t)
                x["window"] = {"day": round(t), "before": round(t - lo), "after": round(hi - t)}
    arms = [{"oid": str(g.value(a, CT.oid) or ""), "name": str(g.value(a, CT.name) or "")} for a in g.objects(s, CT.hasArm)]
    epochs = [{"oid": str(g.value(e, CT.oid) or ""), "name": str(g.value(e, CT.name) or "")} for e in g.objects(s, CT.hasEpoch)]
    subjects = [x for x in g.subjects(CT.studyId, Literal(sid)) if (x, RDF.type, CT.StudySubject) in g]
    sites = {str(g.value(x, CT.siteId)) for x in g.subjects(CT.participatesIn, s)}
    forms = {f for pv in g.objects(s, CT.hasProtocolVersion) for f in g.subjects(CT.inProtocolVersion, pv) if (f, RDF.type, CT.FormDefinition) in g}
    vl = sorted(visits.values(), key=lambda x: (x["order"] if x["order"] is not None else 10 ** 6, x["oid"]))
    no_window = [x["oid"] for x in vl if x["window"] is None and not x["anchor"]]
    gaps = []
    if not anchors:
        gaps.append({"id": "anchor", "text": "No day-0 visit, so there are no study days and no visit-window checks until one is chosen."})
    if vl and no_window:
        gaps.append({"id": "windows", "text": f"{len(no_window)} of {len(vl)} visits have no window, so they can't be checked for timing."})
    if not arms:
        gaps.append({"id": "arms", "text": "No arms, so arm-specific visits and dosing can't be checked."})
    if not epochs:
        gaps.append({"id": "epochs", "text": "No epochs (screening, treatment, follow-up...)."})
    return {"studyId": sid, "title": str(g.value(s, CT.title) or "") or None,
            "protocolVersions": sorted({ver for ver, _, _ in vis} | {str(g.value(pv, CT.versionId)) for pv in g.objects(s, CT.hasProtocolVersion)}),
            "visits": vl, "arms": arms, "epochs": epochs, "anchor": sorted(anchors)[0] if anchors else None,
            "forms": len(forms), "subjects": len(subjects), "sites": len(sites), "gaps": gaps}


def odm_summary(path, name):
    """The same summary export_bundle.py writes to the ODM files tab's manifest."""
    root = ET.parse(path).getroot()
    ln = lambda e: e.tag.split("}")[-1]
    count = lambda n: sum(1 for e in root.iter() if ln(e) == n)
    attrs = lambda n, at: sorted({e.get(at) for e in root.iter() if ln(e) == n and e.get(at)})
    clinical = count("ClinicalData") > 0
    s = {"name": name, "bytes": Path(path).stat().st_size, "odmVersion": root.get("ODMVersion"), "fileType": root.get("FileType"),
         "fileOID": root.get("FileOID"), "created": root.get("CreationDateTime"), "kind": "clinical" if clinical else "metadata",
         "studies": attrs("Study", "OID") or attrs("ClinicalData", "StudyOID"),
         "metaDataVersions": attrs("MetaDataVersion", "OID") or attrs("ClinicalData", "MetaDataVersionOID"),
         "sites": sorted(set(attrs("SiteRef", "LocationOID") + attrs("LocationRef", "LocationOID"))) if clinical else attrs("Location", "OID"),
         "counts": {k: count(k) for k in (["SubjectData", "StudyEventData", "FormData", "ItemData", "AuditRecord", "Query"] if clinical
                                          else ["StudyEventDef", "FormDef", "ItemDef", "CodeList"])}}
    if clinical:
        s["counts"]["SubjectData"] = len({e.get("SubjectKey") for e in root.iter() if ln(e) == "SubjectData"})
    else:
        s["counts"]["FormDef"] += sum(1 for e in root.iter() if ln(e) == "ItemGroupDef" and e.get("Type") == "Form")
    return s


def enc(v):
    if isinstance(v, datetime.datetime):
        return {"$datetime": v.isoformat()}
    if isinstance(v, datetime.date):
        return {"$date": v.isoformat()}
    if isinstance(v, dict):
        return {k: enc(x) for k, x in v.items()}
    if isinstance(v, list):
        return [enc(x) for x in v]
    return v


try:
    t0 = time.time()
    b = Builder()
    resolved = []
    for spec in a.inputs:
        fmt, path = spec.split("=", 1)
        if fmt == "auto":
            fmt = formats.detect(path)
            if fmt is None:
                raise ValueError(f"Couldn't tell what kind of file {Path(path).name} is. Choose USDM, OpenStudyBuilder or ODM.")
        resolved.append((formats.get_importer(fmt), path))
        report["inputs"].append({"format": fmt, "name": Path(path).name})
    for imp, path in sorted(resolved, key=lambda x: x[0].stage):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            notes = imp.load([path], b)
        report["notes"] += [str(n) for n in notes or []] + [l for l in out.getvalue().splitlines() if l.strip()]
        if imp.name == "odm" and os.path.exists(path):
            report["sourceFiles"].append(odm_summary(path, Path(path).name))
    if a.manual:
        report["inputs"].append({"format": "manual", "name": "typed in"})
        report["notes"] += build_manual(b, json.loads(Path(a.manual).read_text()))
    if a.patch:
        report["notes"] += apply_patch(b, json.loads(Path(a.patch).read_text()))
    ids = sorted(str(b.g.value(x, CT.studyId)) for x in b.g.subjects(RDF.type, CT.Study) if b.g.value(x, CT.studyId) is not None)
    if not ids:
        raise ValueError("No study was found in what was imported. An ODM file needs its Study and MetaDataVersion (the study design), not only clinical data.")
    n = compute_study_days(b.g)
    report["studies"] = [describe(b.g, s) for s in ids]
    if a.usdm_out:
        try:
            formats.get_exporter("usdm").export(b.g, a.usdm_out, study_id=ids[0])
            report["usdm"] = Path(a.usdm_out).name
        except Exception as e:
            report["notes"].append(f"could not save the design as USDM: {e}")
    with contextlib.redirect_stdout(io.StringIO()):
        steps = graph_writer.plan(b.g)
    bundle = {"format": "open-ct-bundle/1", "created": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "setup": graph_writer.setup_statements(),
              "steps": [{"cypher": q, "kind": kind, "rows": enc(rows)} for q, rows, kind in steps],
              "counts": {"nodes": sum(len(r) for _, r, k in steps if k == "nodes"), "relationships": sum(len(r) for _, r, k in steps if k == "relationships")}}
    with gzip.open(a.out, "wt", encoding="utf-8") as fh:
        json.dump(bundle, fh, separators=(",", ":"))
    by_label = {}
    for q, rows, kind in steps:
        if kind == "nodes":
            label = q.split("MERGE (n:", 1)[1].split(" ", 1)[0].split(":", 1)[0].split("{", 1)[0]
            by_label[label] = by_label.get(label, 0) + len(rows)
    report["counts"] = {**bundle["counts"], "byLabel": dict(sorted(by_label.items())), "studyDays": n}
    report["seconds"] = round(time.time() - t0, 1)
    report["ok"] = True
    done(0)
except SystemExit:
    raise
except Exception as e:
    report["error"] = str(e) or type(e).__name__
    report["trace"] = traceback.format_exc(limit=6)
    done(2)
