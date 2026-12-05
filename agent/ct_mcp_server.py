"""Trial Conduct MCP server: lets an AI agent answer clinical trial operations questions from the Trial Conduct graph
(an ArcadeDB server, over Bolt), with evidence. Every tool is read-only and returns the records it used.

Run:   pip install "mcp" neo4j         (neo4j is the Bolt client library; see graphdb.py)
       ARCADEDB_PASSWORD=... python agent/ct_mcp_server.py      (stdio; normally started by Claude, see agent/README.md)
Env:   ARCADEDB_URI (default bolt://localhost:7687), ARCADEDB_USER (root), ARCADEDB_PASSWORD, ARCADEDB_DATABASE (trialconduct),
       CT_AS_OF (YYYY-MM-DD, default today),
       CT_STUDY (optional: the study ID tools use when none is named; default: the study with subject data)
"""
import datetime as dt, os, re, sys
from pathlib import Path
import neo4j

try:  # mcp >= 2
    from mcp.server.mcpserver import MCPServer as _Server
except ImportError:  # mcp 1.x
    from mcp.server.fastmcp import FastMCP as _Server

ROOT = Path(__file__).resolve().parent.parent / "core"  # the trial-conduct-core submodule: graphdb.py, cypher/
sys.path.insert(0, str(ROOT))
import graphdb  # noqa: E402
INSTRUCTIONS = """You are answering questions about clinical trial operations from a graph built on the Trial Conduct
ontology: study design and the schedule of activities (visits, windows, forms), and conduct (subjects, consent,
visits that happened, collected values, audit trail, deviations, queries), safety (adverse events, safety reports), and dosing
(regimens, doses, kits, accountability).
- Use the specific tools first (study_overview, schedule_of_activities, subject_timeline, visits_due, site_scorecard,
  explain_value, adverse_events, safety_reporting_status, deviation_log, subject_dosing, drug_accountability,
  run_rule_checks); use read_query only when none fits, and call describe_model before writing Cypher.
- Base every statement on tool results and cite the evidence they return (subject keys, visit OIDs, item OIDs, keys).
- Study day 0 is the subject's anchor (baseline) visit; windows are in days relative to it.
- If the data doesn't show something, say so; don't guess. Subjects are pseudonymous; never try to re-identify them.
- Dates are evaluated as of the server's as_of date, which every tool reports."""
server = _Server("trial-conduct", instructions=INSTRUCTIONS)
_driver = None


def db():
    global _driver
    if _driver is None:
        _driver = graphdb.driver()
    return _driver


def as_of():
    return dt.date.fromisoformat(os.environ["CT_AS_OF"]) if os.environ.get("CT_AS_OF") else dt.date.today()


def _clean(v):
    if isinstance(v, (neo4j.time.Date, dt.date)) and not isinstance(v, (neo4j.time.DateTime, dt.datetime)):
        return str(v)[:10]
    if isinstance(v, (neo4j.time.DateTime, dt.datetime)):
        return str(v)
    if isinstance(v, float):
        return round(v, 2)
    if isinstance(v, list):
        return [_clean(x) for x in v]
    if isinstance(v, dict):
        return {k: _clean(x) for k, x in v.items()}
    return v


def q(cypher, **params):
    with db().session(default_access_mode=neo4j.READ_ACCESS) as s:
        return [_clean(r.data()) for r in s.run(cypher, asOf=as_of(), **params)]


def one(cypher, **params):
    rows = q(cypher, **params)
    return rows[0] if rows else None


def default_study(study):
    """The study a tool works on: the one asked for, else CT_STUDY (the deployment's chosen study), else None."""
    return study or os.environ.get("CT_STUDY") or None


def resolve_study(study):
    study = default_study(study)
    return one("""MATCH (s:Study) WHERE $x IS NULL OR s.studyId = $x OR toLower(s.studyId) CONTAINS toLower($x) OR toLower(coalesce(s.title, '')) CONTAINS toLower($x)
                  RETURN s.studyId AS studyId, s.title AS title
                ORDER BY EXISTS { MATCH (:StudySubject {studyId: s.studyId}) } DESC, s.studyId LIMIT 1""", x=study)


def resolve_subject(subject):
    return one("""MATCH (s:StudySubject) WHERE s.subjectKey = $x OR s.studyId + '|' + s.subjectKey = $x
                  RETURN s.studyId AS studyId, s.subjectKey AS subjectKey LIMIT 1""", x=subject)


# ------------------------------------------------------------------ discovery

@server.tool()
def describe_model() -> dict:
    """What's in the graph: node labels with counts, relationship types, business rules and reference code lists.
    Call this before writing Cypher for read_query."""
    labels = q("MATCH (n) UNWIND labels(n) AS l RETURN l AS label, count(*) AS nodes ORDER BY nodes DESC, label")
    rels = q("MATCH ()-[r]->() RETURN type(r) AS type, count(*) AS n ORDER BY n DESC, type")
    lists = q("MATCH (n:Reference) WITH [l IN labels(n) WHERE l <> 'Reference'][0] AS list, collect(n.code) AS codes RETURN list, codes ORDER BY list")
    rules = re.findall(r"^// ([a-z0-9-]+): (.*)$", (ROOT / "cypher" / "checks.cypher").read_text(), re.M)
    return {"as_of": str(as_of()), "labels": labels, "relationship_types": rels, "reference_lists": lists,
            "rules": [{"id": i, "title": t} for i, t in rules],
            "tips": ["Design: (:Study)-[:HAS_PROTOCOL_VERSION]->(:ProtocolVersion)<-[:IN_PROTOCOL_VERSION]-(:PlannedVisit {oid})",
                     "Timing: (:TimingConstraint {targetOffsetDays, earliestOffsetDays, latestOffsetDays})-[:CONSTRAINS]->(visit), -[:RELATIVE_TO]->(anchor visit)",
                     "Conduct: (:VisitOccurrence {visitDate, studyDay})-[:FOR_SUBJECT]->(:StudySubject {studyId, subjectKey}); -[:OCCURRENCE_OF]->(:PlannedVisit)",
                     "Data: (:FormInstance)-[:COLLECTED_AT]->(visit occurrence); (:FormInstance)-[:HAS_ITEM_VALUE]->(:ItemValue {value})-[:VALUE_FOR]->(:ItemDefinition {oid})",
                     "Safety: (:AdverseEvent {preferredTerm, startedOn, serious, awareOn})-[:EXPERIENCED_BY]->(subject); (:SafetyReport {submittedOn})-[:REPORT_OF]->(event); (:ProtocolDeviation)-[:RELATED_ADVERSE_EVENT]->(event)",
                     "Dosing: (:DoseAdministration {doseStartOn, doseAmount})-[:DOSED_SUBJECT]->(subject), -[:PRODUCT_GIVEN]->(:InvestigationalProduct); (:AccountabilityRecord {units, recordedOn})-[:RECORD_OF_KIT]->(:DrugKit {kitNumber, lotNumber})",
                     "Reference nodes are matched by code, e.g. (:SubjectStatus {code:'ENROLLED'})"]}


@server.tool()
def find(text: str, limit: int = 10) -> dict:
    """Find studies, sites, subjects, visits, forms or items by ID, OID, subject key or name."""
    rows = q("""MATCH (n) WHERE NOT n:Reference AND (n.studyId = $t OR n.siteId = $t OR n.subjectKey = $t OR n.oid = $t OR n.key = $t
                  OR toLower(coalesce(n.name, '')) CONTAINS toLower($t))
                RETURN labels(n) AS labels, n.name AS name, coalesce(n.subjectKey, n.oid, n.siteId, n.studyId, n.key) AS id,
                       n.studyId AS studyId ORDER BY CASE WHEN id = $t THEN 0 ELSE 1 END, id, name LIMIT $limit""", t=text, limit=limit)
    return {"as_of": str(as_of()), "matches": rows}


# ------------------------------------------------------------------ design

@server.tool()
def study_overview(study: str | None = None) -> dict:
    """A study's design and status: protocol versions (with effective dates), arms, epochs, sites, and subject
    counts by status and site."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'. Try find()."}
    sid = st["studyId"]
    versions = q("""MATCH (s:Study {studyId: $sid})-[:HAS_PROTOCOL_VERSION]->(p) OPTIONAL MATCH (p)-[:SUPERSEDES]->(old)
                    RETURN p.versionId AS version, p.effectiveFrom AS effectiveFrom, old.versionId AS supersedes ORDER BY effectiveFrom""", sid=sid)
    arms = q("MATCH (:Study {studyId: $sid})-[:HAS_ARM]->(a) RETURN a.oid AS oid, a.name AS name ORDER BY oid", sid=sid)
    epochs = q("MATCH (:Study {studyId: $sid})-[:HAS_EPOCH]->(e) OPTIONAL MATCH (e)-[:EPOCH_TYPE]->(t) OPTIONAL MATCH (v:PlannedVisit)-[:IN_EPOCH]->(e) WITH e, t, min(v.orderNumber) AS firstVisit RETURN e.oid AS oid, e.name AS name, t.code AS type ORDER BY coalesce(e.orderNumber, firstVisit, 999), oid", sid=sid)
    by_status = q("""MATCH (s:StudySubject {studyId: $sid})-[:SUBJECT_STATUS]->(st) RETURN st.code AS status, count(*) AS subjects ORDER BY subjects DESC""", sid=sid)
    by_site = q("""MATCH (s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site), (s)-[:SUBJECT_STATUS]->(st)
                   RETURN site.siteId AS site, site.name AS name, count(*) AS subjects,
                          sum(CASE WHEN st.code IN ['ENROLLED','COMPLETED','WITHDRAWN'] THEN 1 ELSE 0 END) AS randomized,
                          sum(CASE WHEN st.code = 'SCREEN_FAILED' THEN 1 ELSE 0 END) AS screenFailed ORDER BY site""", sid=sid)
    return {"as_of": str(as_of()), "study": st, "protocolVersions": versions, "arms": arms, "epochs": epochs,
            "subjectsByStatus": by_status, "subjectsBySite": by_site}


@server.tool()
def schedule_of_activities(study: str | None = None, version: str | None = None) -> dict:
    """The schedule of activities for a protocol version (default: the latest): each visit in order with its type,
    epoch, arm restriction, target day and allowed window relative to its reference visit, and the forms and
    activities done there."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'. Try find()."}
    pv = one("""MATCH (:Study {studyId: $sid})-[:HAS_PROTOCOL_VERSION]->(p) WHERE $v IS NULL OR p.versionId = $v
                RETURN p.versionId AS version, p.effectiveFrom AS effectiveFrom ORDER BY p.effectiveFrom DESC LIMIT 1""", sid=st["studyId"], v=version)
    if not pv:
        return {"error": f"No protocol version '{version}' in {st['studyId']}."}
    visits = q("""MATCH (v:PlannedVisit)-[:IN_PROTOCOL_VERSION]->(:ProtocolVersion {key: 'PV|' + $sid + '|' + $v})
        OPTIONAL MATCH (v)-[:VISIT_TYPE]->(vt) OPTIONAL MATCH (v)-[:IN_EPOCH]->(ep)
        OPTIONAL MATCH (t:TimingConstraint)-[:CONSTRAINS]->(v) OPTIONAL MATCH (t)-[:RELATIVE_TO]->(r)
        CALL (v) { OPTIONAL MATCH (v)-[:FOR_ARM]->(a) WITH a ORDER BY a.oid RETURN collect(a.oid) AS arms }
        CALL (v) { OPTIONAL MATCH (v)-[:EXPECTS_FORM]->(f) WITH f ORDER BY f.oid RETURN collect(f.oid) AS forms }
        CALL (v) { OPTIONAL MATCH (sa:ScheduledActivity)-[:AT_VISIT]->(v), (sa)-[:OF_ACTIVITY]->(act) WITH act ORDER BY act.name RETURN collect(act.name) AS activities }
        RETURN v.oid AS visit, v.name AS name, vt.code AS type, ep.name AS epoch, coalesce(v.isAnchor, false) AS anchor,
               t.targetOffsetDays AS targetDay, t.earliestOffsetDays AS windowFrom, t.latestOffsetDays AS windowTo, r.oid AS relativeTo,
               arms AS onlyForArms, forms, activities
        ORDER BY coalesce(v.orderNumber, 999), visit""", sid=st["studyId"], v=pv["version"])
    return {"as_of": str(as_of()), "study": st["studyId"], "protocolVersion": pv, "visits": visits,
            "note": "Days are relative to the anchor visit (day 0). A visit with no onlyForArms applies to every arm."}


# ------------------------------------------------------------------ subjects

def _due(sid=None, site=None, subject=None, horizon=14):
    return q("""MATCH (s:StudySubject)-[:SUBJECT_STATUS]->(:SubjectStatus {code: 'ENROLLED'})
        WHERE s.referenceStartDate IS NOT NULL AND ($sid IS NULL OR s.studyId = $sid) AND ($subject IS NULL OR s.subjectKey = $subject)
          AND ($site IS NULL OR EXISTS { MATCH (s)-[:ENROLLED_AT]->(:Site {siteId: $site}) })
        MATCH (c:InformedConsent)-[:CONSENT_OF]->(s), (c)-[:CONSENTED_VERSION]->(pv)
        WHERE NOT EXISTS { MATCH (c2:InformedConsent)-[:CONSENT_OF]->(s), (c2)-[:CONSENTED_VERSION]->(pv2)-[:SUPERSEDES*1..]->(pv) }
        MATCH (v:PlannedVisit)-[:IN_PROTOCOL_VERSION]->(pv), (t:TimingConstraint)-[:CONSTRAINS]->(v), (t)-[:RELATIVE_TO]->(r)
        WHERE r.isAnchor = true AND NOT EXISTS { MATCH (v)-[:FOR_ARM]->(arm) WHERE NOT (s)-[:ASSIGNED_ARM]->(arm) }
          AND NOT EXISTS { MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(s), (o)-[:OCCURRENCE_OF]->(x) WHERE x.oid = v.oid }
        WITH s, v, s.referenceStartDate + duration({days: t.earliestOffsetDays}) AS opens,
             s.referenceStartDate + duration({days: t.latestOffsetDays}) AS closes
        WHERE opens <= $asOf + duration({days: $h})
        OPTIONAL MATCH (s)-[:ENROLLED_AT]->(site)
        OPTIONAL MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(s) WHERE EXISTS { MATCH (d)-[:RELATED_PLANNED_VISIT]->(px) WHERE px.oid = v.oid }
        RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, v.oid AS visit, opens AS windowOpens, closes AS windowCloses,
               CASE WHEN closes < $asOf THEN 'overdue' WHEN opens <= $asOf THEN 'due now' ELSE 'upcoming' END AS status,
               d IS NOT NULL AS missedVisitReported
        ORDER BY windowCloses, subject, visit""", sid=sid, site=site, subject=subject, h=horizon)


@server.tool()
def subject_timeline(subject: str) -> dict:
    """One subject's story: status, site, arm, consents (and which protocol version), every visit with its date,
    study day and window (in or out), forms collected vs expected, adverse events, deviations, queries, and the visits due next."""
    sj = resolve_subject(subject)
    if not sj:
        return {"error": f"No subject '{subject}'. Use the subject key, e.g. 'S01-1001'."}
    head = one("""MATCH (s:StudySubject {studyId: $sid, subjectKey: $k}) OPTIONAL MATCH (s)-[:SUBJECT_STATUS]->(st)
        OPTIONAL MATCH (s)-[:ENROLLED_AT]->(site) OPTIONAL MATCH (s)-[:ASSIGNED_ARM]->(arm)
        RETURN s.studyId + '|' + s.subjectKey AS subject, st.code AS status, site.siteId AS site, arm.name AS arm,
               s.screenedOn AS screenedOn, s.referenceStartDate AS day0, s.withdrawnOn AS withdrawnOn""", sid=sj["studyId"], k=sj["subjectKey"])
    consents = q("""MATCH (c:InformedConsent)-[:CONSENT_OF]->(:StudySubject {studyId: $sid, subjectKey: $k}), (c)-[:CONSENTED_VERSION]->(p)
                    RETURN p.versionId AS version, c.signedOn AS signedOn ORDER BY signedOn""", sid=sj["studyId"], k=sj["subjectKey"])
    visits = q("""MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v)
        OPTIONAL MATCH (o)-[:VISIT_STATUS]->(vs) OPTIONAL MATCH (t:TimingConstraint)-[:CONSTRAINS]->(v)
        CALL (o, v) { OPTIONAL MATCH (v)-[:EXPECTS_FORM]->(f) WHERE NOT EXISTS { MATCH (fi:FormInstance)-[:COLLECTED_AT]->(o) WHERE (fi)-[:INSTANCE_OF]->(f) }
                      WITH f ORDER BY f.oid RETURN collect(f.oid) AS missingForms }
        CALL (o) { OPTIONAL MATCH (d:ProtocolDeviation)-[:RELATED_VISIT]->(o) OPTIONAL MATCH (d)-[:DEVIATION_CATEGORY]->(dc) WITH dc ORDER BY dc.code RETURN collect(dc.code) AS deviations }
        RETURN v.oid AS visit, o.repeatKey AS repeat, o.visitDate AS date, o.studyDay AS studyDay, vs.code AS status,
               t.earliestOffsetDays AS windowFrom, t.latestOffsetDays AS windowTo,
               CASE WHEN t IS NULL OR o.studyDay IS NULL THEN null ELSE o.studyDay >= t.earliestOffsetDays AND o.studyDay <= t.latestOffsetDays END AS inWindow,
               missingForms, deviations, o.key AS evidence
        ORDER BY date, visit, repeat""", sid=sj["studyId"], k=sj["subjectKey"])
    devs = q("""MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(:StudySubject {studyId: $sid, subjectKey: $k}), (d)-[:DEVIATION_CATEGORY]->(c)
                OPTIONAL MATCH (d)-[:RELATED_PLANNED_VISIT]->(pv) OPTIONAL MATCH (d)-[:RELATED_VISIT]->(o)-[:OCCURRENCE_OF]->(ov)
                OPTIONAL MATCH (d)-[:DEVIATION_CLASS]->(k) OPTIONAL MATCH (d)-[:RELATED_ADVERSE_EVENT]->(a)
                RETURN c.code AS category, k.code AS class, a.key AS adverseEvent, d.occurredOn AS occurredOn, d.resolvedOn AS resolvedOn, coalesce(ov.oid, pv.oid) AS visit, d.reportedOn AS reportedOn, d.text AS text, d.key AS evidence ORDER BY occurredOn, evidence""",
             sid=sj["studyId"], k=sj["subjectKey"])
    queries = q("""MATCH (qy:DataQuery)-[:RAISED_ON]->(iv)-[:VALUE_FOR]->(i), (qy)-[:QUERY_STATUS]->(st), (fi:FormInstance)-[:HAS_ITEM_VALUE]->(iv),
                         (fi)-[:COLLECTED_AT]->(o)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v)
                   RETURN qy.key AS query, st.code AS status, v.oid AS visit, i.oid AS item, iv.value AS value, qy.openedOn AS openedOn,
                          duration.inDays(qy.openedOn, coalesce(qy.closedOn, $asOf)).days AS daysOpen ORDER BY openedOn, query""", sid=sj["studyId"], k=sj["subjectKey"])
    return {"as_of": str(as_of()), "subject": head, "consents": consents, "visits": visits, "adverseEvents": _adverse_events(sid=sj["studyId"], subject=sj["subjectKey"]), "deviations": devs,
            "queries": queries, "nextVisits": _due(subject=sj["subjectKey"], sid=sj["studyId"], horizon=60)}


@server.tool()
def visits_due(site: str | None = None, study: str | None = None, days_ahead: int = 14) -> dict:
    """Visits that are overdue (window closed, no visit), due now (window open) or upcoming within days_ahead, for
    active subjects, optionally for one site. Overdue visits without a missed-visit deviation need follow-up."""
    st = resolve_study(study) if default_study(study) else None
    rows = _due(sid=st["studyId"] if st else None, site=site, horizon=days_ahead)
    summary = {}
    for r in rows:
        summary[r["status"]] = summary.get(r["status"], 0) + 1
    return {"as_of": str(as_of()), "site": site, "summary": summary, "visits": rows[:200], "truncated": len(rows) > 200}


# ------------------------------------------------------------------ data quality

@server.tool()
def site_scorecard(study: str | None = None) -> dict:
    """Per-site operational quality: subjects, visits, out-of-window visits, unreported deviations, missed visits,
    missing forms, open and aged queries, values changed without a reason, adverse events and deviations. Use it to compare sites."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'."}
    rows = q("""MATCH (site:Site)<-[:ENROLLED_AT]-(s:StudySubject {studyId: $sid})
        CALL (s) { OPTIONAL MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(s) RETURN count(o) AS visits }
        CALL (s) { OPTIONAL MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(s), (o)-[:OCCURRENCE_OF]->(v)<-[:CONSTRAINS]-(t)-[:RELATIVE_TO]->(r)
                   WHERE r.isAnchor = true AND (o.studyDay < t.earliestOffsetDays OR o.studyDay > t.latestOffsetDays)
                   RETURN count(o) AS outOfWindow,
                          sum(CASE WHEN o IS NULL OR EXISTS { MATCH (d:ProtocolDeviation)-[:RELATED_VISIT]->(o) } THEN 0 ELSE 1 END) AS outOfWindowUnreported }
        CALL (s) { OPTIONAL MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(s), (o)-[:VISIT_STATUS]->(:VisitStatus {code: 'VISIT_COMPLETED'}),
                                  (o)-[:OCCURRENCE_OF]->(v)-[:EXPECTS_FORM]->(f)
                   WHERE NOT EXISTS { MATCH (fi:FormInstance)-[:COLLECTED_AT]->(o) WHERE (fi)-[:INSTANCE_OF]->(f) }
                   RETURN count(f) AS missingForms }
        CALL (s) { OPTIONAL MATCH (qy:DataQuery)-[:RAISED_ON]->(iv)<-[:HAS_ITEM_VALUE]-(:FormInstance)-[:COLLECTED_AT]->(:VisitOccurrence)-[:FOR_SUBJECT]->(s),
                                  (qy)-[:QUERY_STATUS]->(qs:QueryStatus {code: 'QUERY_OPEN'})
                   RETURN count(qy) AS openQueries, sum(CASE WHEN qy IS NOT NULL AND duration.inDays(qy.openedOn, $asOf).days > 30 THEN 1 ELSE 0 END) AS queriesOver30Days }
        CALL (s) { OPTIONAL MATCH (a:AuditRecord)<-[:HAS_AUDIT]-(:ItemValue)<-[:HAS_ITEM_VALUE]-(:FormInstance)-[:COLLECTED_AT]->(:VisitOccurrence)-[:FOR_SUBJECT]->(s)
                   WHERE size(coalesce(a.reasonForChange, '')) = 0 AND EXISTS { MATCH (a)-[:TRANSACTION_TYPE]->(tx) WHERE tx.code IN ['Update', 'Remove'] }
                   RETURN count(a) AS changesWithoutReason }
        CALL (s) { OPTIONAL MATCH (ae:AdverseEvent)-[:EXPERIENCED_BY]->(s) RETURN count(ae) AS aes, sum(CASE WHEN ae.serious THEN 1 ELSE 0 END) AS saes }
        CALL (s) { OPTIONAL MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(s)
                   RETURN count(d) AS devs, sum(CASE WHEN EXISTS { MATCH (d)-[:DEVIATION_CLASS]->(:DeviationClass {code: 'IMPORTANT'}) } THEN 1 ELSE 0 END) AS important }
        RETURN site.siteId AS site, site.name AS name, count(s) AS subjects, sum(visits) AS visits, sum(outOfWindow) AS outOfWindow,
               sum(outOfWindowUnreported) AS outOfWindowUnreported, sum(missingForms) AS missingForms, sum(openQueries) AS openQueries,
               sum(queriesOver30Days) AS queriesOver30Days, sum(changesWithoutReason) AS changesWithoutReason,
               sum(aes) AS adverseEvents, sum(saes) AS seriousAdverseEvents, sum(devs) AS deviations, sum(important) AS importantDeviations
        ORDER BY site""", sid=st["studyId"])
    overdue = {}
    for r in _due(sid=st["studyId"], horizon=0):
        if r["status"] == "overdue" and not r["missedVisitReported"]:
            overdue[r["site"]] = overdue.get(r["site"], 0) + 1
    for r in rows:
        r["missedVisitsUnreported"] = overdue.get(r["site"], 0)
    return {"as_of": str(as_of()), "study": st["studyId"], "sites": rows,
            "note": "Out-of-window counts use visits timed from the anchor visit. Run run_rule_checks for the full rule set."}


@server.tool()
def explain_value(subject: str, visit: str, item: str) -> dict:
    """Everything about one collected value: the item definition (question, type, unit, range, allowed codes),
    the value, whether it's plausible, its audit trail (who changed it, when, why) and any queries on it."""
    sj = resolve_subject(subject)
    if not sj:
        return {"error": f"No subject '{subject}'."}
    rows = q("""MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v {oid: $visit}),
                      (fi:FormInstance)-[:COLLECTED_AT]->(o), (fi)-[:HAS_ITEM_VALUE]->(iv)-[:VALUE_FOR]->(i {oid: $item})
        OPTIONAL MATCH (i)-[:DATA_TYPE]->(dtp) OPTIONAL MATCH (i)-[:UNIT]->(u)
        CALL (i) { OPTIONAL MATCH (i)-[:USES_CODE_LIST]->()-[:HAS_CODE_LIST_ITEM]->(ci) WITH ci ORDER BY ci.codedValue RETURN collect(ci.codedValue + '=' + coalesce(ci.decode, '')) AS allowed }
        CALL (iv) { OPTIONAL MATCH (iv)-[:HAS_AUDIT]->(a) OPTIONAL MATCH (a)-[:TRANSACTION_TYPE]->(tx) WITH a, tx ORDER BY a.changedAt
                    RETURN collect(CASE WHEN a IS NULL THEN null ELSE {type: tx.code, by: a.changedBy, at: a.changedAt, reason: a.reasonForChange} END) AS audit }
        CALL (iv) { OPTIONAL MATCH (qy:DataQuery)-[:RAISED_ON]->(iv) OPTIONAL MATCH (qy)-[:QUERY_STATUS]->(qs) WITH qy, qs ORDER BY qy.openedOn, qy.key
                    RETURN collect(CASE WHEN qy IS NULL THEN null ELSE {query: qy.key, status: qs.code, openedOn: qy.openedOn, closedOn: qy.closedOn, text: qy.text} END) AS queries }
        RETURN o.repeatKey AS visitRepeat, o.visitDate AS visitDate, i.oid AS item, i.question AS question, dtp.code AS dataType, u.symbol AS unit,
               i.rangeLow AS rangeLow, i.rangeHigh AS rangeHigh, allowed, iv.value AS value,
               CASE WHEN size(allowed) > 0 THEN any(x IN allowed WHERE x STARTS WITH iv.value + '=')
                    WHEN toFloat(iv.value) IS NULL THEN null
                    ELSE (i.rangeLow IS NULL OR toFloat(iv.value) >= i.rangeLow) AND (i.rangeHigh IS NULL OR toFloat(iv.value) <= i.rangeHigh) END AS plausible,
               audit, queries, iv.key AS evidence""", sid=sj["studyId"], k=sj["subjectKey"], visit=visit, item=item)
    if not rows:
        return {"error": f"No value for {item} at {visit} for {subject}. Check subject_timeline for the visits and forms collected."}
    return {"as_of": str(as_of()), "subject": f"{sj['studyId']}|{sj['subjectKey']}", "visit": visit, "values": rows}


# ------------------------------------------------------------------ safety and deviations

def _adverse_events(sid=None, site=None, subject=None, serious=False):
    return q("""MATCH (a:AdverseEvent)-[:EXPERIENCED_BY]->(s:StudySubject)-[:ENROLLED_AT]->(site)
        WHERE ($sid IS NULL OR s.studyId = $sid) AND ($subject IS NULL OR s.subjectKey = $subject) AND ($site IS NULL OR site.siteId = $site)
          AND ($serious = false OR a.serious = true)
        OPTIONAL MATCH (a)-[:AE_SEVERITY]->(sev) OPTIONAL MATCH (a)-[:CAUSALITY]->(c) OPTIONAL MATCH (a)-[:AE_OUTCOME]->(out)
        OPTIONAL MATCH (a)-[:ACTION_TAKEN]->(act) OPTIONAL MATCH (s)-[:ASSIGNED_ARM]->(arm)
        CALL (a) { OPTIONAL MATCH (a)-[:SERIOUSNESS_CRITERION]->(k) WITH k ORDER BY k.code RETURN collect(k.code) AS criteria }
        CALL (a) { OPTIONAL MATCH (d:ProtocolDeviation)-[:RELATED_ADVERSE_EVENT]->(a) WITH d ORDER BY d.key RETURN collect(d.key) AS deviations }
        RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, arm.name AS arm, a.verbatimTerm AS verbatim, a.preferredTerm AS term,
               a.bodySystem AS bodySystem, a.startedOn AS startedOn, a.endedOn AS endedOn, a.serious AS serious, criteria, sev.code AS severity,
               a.toxicityGrade AS grade, c.code AS causality, a.expected AS expected, out.code AS outcome, act.code AS actionTaken,
               s.referenceStartDate IS NOT NULL AND a.startedOn >= s.referenceStartDate AS treatmentEmergent, deviations, a.key AS evidence
        ORDER BY startedOn, evidence""", sid=sid, site=site, subject=subject, serious=serious)


def _tally(rows, field):
    out = {}
    for r in rows:
        k = str(r.get(field)) if r.get(field) is not None else "none"
        out[k] = out.get(k, 0) + 1
    return dict(sorted(out.items()))


@server.tool()
def adverse_events(study: str | None = None, site: str | None = None, subject: str | None = None, serious_only: bool = False) -> dict:
    """Adverse events with severity, seriousness, causality, outcome, action taken, whether treatment-emergent, and linked
    deviations, for a study, site or subject, with counts by arm and term. Use safety_reporting_status for reporting deadlines."""
    st, sj = resolve_study(study), resolve_subject(subject) if subject else None
    if not st or (subject and not sj):
        return {"error": f"No {'subject ' + repr(subject) if st else 'study matching ' + repr(study)}."}
    rows = _adverse_events(sid=sj["studyId"] if sj else st["studyId"], site=site, subject=sj["subjectKey"] if sj else None, serious=serious_only)
    return {"as_of": str(as_of()), "study": sj["studyId"] if sj else st["studyId"], "total": len(rows), "serious": sum(1 for r in rows if r["serious"]),
            "treatmentEmergent": sum(1 for r in rows if r["treatmentEmergent"]), "byArm": _tally(rows, "arm"), "byTerm": _tally(rows, "term"),
            "events": rows[:100], "truncated": len(rows) > 100,
            "note": "Treatment-emergent means started on or after the subject's day 0. Severity (intensity) and seriousness are different things."}


@server.tool()
def safety_reporting_status(study: str | None = None, site: str | None = None) -> dict:
    """Every serious adverse event with its reporting clock: when the site became aware, when the sponsor was first told (24 hours),
    whether it is a SUSAR, and when the regulator was due and told (7 days if fatal or life-threatening, else 15)."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'."}
    rows = q("""MATCH (a:AdverseEvent {serious: true})-[:EXPERIENCED_BY]->(s:StudySubject)-[:ENROLLED_AT]->(site)
        WHERE s.studyId = $sid AND ($site IS NULL OR site.siteId = $site)
        OPTIONAL MATCH (a)-[:CAUSALITY]->(c)
        CALL (a) { OPTIONAL MATCH (a)-[:SERIOUSNESS_CRITERION]->(k) WITH k ORDER BY k.code RETURN collect(k.code) AS criteria }
        CALL (a) { OPTIONAL MATCH (r:SafetyReport)-[:REPORT_OF]->(a) WHERE EXISTS { MATCH (r)-[:REPORT_RECIPIENT]->(:ReportRecipient {code: 'RECIPIENT_SPONSOR'}) }
                   RETURN min(r.submittedOn) AS sponsorTold }
        CALL (a) { OPTIONAL MATCH (r:SafetyReport)-[:REPORT_OF]->(a) WHERE EXISTS { MATCH (r)-[:REPORT_RECIPIENT]->(:ReportRecipient {code: 'RECIPIENT_REGULATOR'}) }
                   RETURN min(r.submittedOn) AS regulatorTold }
        CALL (a) { OPTIONAL MATCH (d:ProtocolDeviation)-[:RELATED_ADVERSE_EVENT]->(a) WHERE EXISTS { MATCH (d)-[:DEVIATION_CATEGORY]->(:DeviationCategory {code: 'DEV_SAFETY_REPORTING'}) }
                   RETURN count(d) > 0 AS lateReportDeviation }
        WITH a, s, site, c, criteria, sponsorTold, regulatorTold, lateReportDeviation,
             coalesce(a.expected = false AND c.code IN ['POSSIBLE', 'PROBABLE', 'DEFINITE', 'RELATED'], false) AS susar,
             CASE WHEN any(k IN criteria WHERE k IN ['SER_DEATH', 'SER_LIFE_THREATENING']) THEN 7 ELSE 15 END AS limit
        WITH *, CASE WHEN susar THEN sponsorTold + duration({days: limit}) END AS regulatorDue
        RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, a.preferredTerm AS term, criteria, c.code AS causality, a.expected AS expected,
               a.awareOn AS awareOn, sponsorTold, duration.inDays(a.awareOn, sponsorTold).days AS daysToSponsor,
               CASE WHEN a.awareOn IS NULL THEN 'awareness date missing'
                    WHEN sponsorTold IS NULL AND $asOf > a.awareOn + duration({days: 1}) THEN 'overdue, not reported'
                    WHEN sponsorTold IS NULL THEN 'due'
                    WHEN sponsorTold > a.awareOn + duration({days: 1}) THEN 'reported late' ELSE 'on time' END AS sponsorStatus,
               lateReportDeviation, susar, regulatorDue, regulatorTold,
               CASE WHEN NOT susar THEN null WHEN sponsorTold IS NULL THEN 'clock not started' WHEN regulatorTold <= regulatorDue THEN 'on time'
                    WHEN regulatorTold IS NOT NULL THEN 'reported late' WHEN $asOf > regulatorDue THEN 'overdue, not reported' ELSE 'due' END AS regulatorStatus,
               a.key AS evidence
        ORDER BY awareOn, evidence""", sid=st["studyId"], site=site)
    return {"as_of": str(as_of()), "study": st["studyId"], "seriousEvents": len(rows), "sponsor": _tally(rows, "sponsorStatus"),
            "susars": sum(1 for r in rows if r["susar"]), "regulator": _tally([r for r in rows if r["susar"]], "regulatorStatus"), "events": rows,
            "note": "Dates carry no time, so a report the next calendar day counts as within 24 hours. The regulator's clock starts when the sponsor was first told."}


@server.tool()
def deviation_log(study: str | None = None, site: str | None = None) -> dict:
    """Recorded protocol deviations: category, class (important or not), visit or adverse event concerned, dates, days open and
    corrective action, with counts. Deviations that should exist but don't come from run_rule_checks."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'."}
    rows = q("""MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site), (d)-[:DEVIATION_CATEGORY]->(c)
        WHERE $site IS NULL OR site.siteId = $site
        OPTIONAL MATCH (d)-[:DEVIATION_CLASS]->(k) OPTIONAL MATCH (d)-[:RELATED_ADVERSE_EVENT]->(a)
        OPTIONAL MATCH (d)-[:RELATED_PLANNED_VISIT]->(pv) OPTIONAL MATCH (d)-[:RELATED_VISIT]->(o)-[:OCCURRENCE_OF]->(ov)
        RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, c.code AS category, k.code AS class, coalesce(ov.oid, pv.oid) AS visit,
               a.key AS adverseEvent, d.occurredOn AS occurredOn, d.reportedOn AS reportedOn, d.resolvedOn AS resolvedOn,
               CASE WHEN d.resolvedOn IS NULL THEN duration.inDays(d.reportedOn, $asOf).days END AS daysOpen, d.text AS text,
               d.correctiveAction AS correctiveAction, d.key AS evidence
        ORDER BY reportedOn, evidence""", sid=st["studyId"], site=site)
    return {"as_of": str(as_of()), "study": st["studyId"], "total": len(rows), "byClass": _tally(rows, "class"), "byCategory": _tally(rows, "category"),
            "open": sum(1 for r in rows if r["resolvedOn"] is None), "deviations": rows[:100], "truncated": len(rows) > 100}


# ------------------------------------------------------------------ dosing and drug accountability

@server.tool()
def subject_dosing(subject: str) -> dict:
    """One subject's study drug: the planned regimen for their arm by protocol version, every dose given or missed, and each kit with
    units dispensed, returned and used and compliance against the regimen in force."""
    sj = resolve_subject(subject)
    if not sj:
        return {"error": f"No subject '{subject}'."}
    p = {"sid": sj["studyId"], "k": sj["subjectKey"]}
    plan = q("""MATCH (s:StudySubject {studyId: $sid, subjectKey: $k})-[:ASSIGNED_ARM]->(arm)<-[:REGIMEN_FOR_ARM]-(r:DosingRegimen)-[:REGIMEN_IN_VERSION]->(pv), (r)-[:REGIMEN_PRODUCT]->(p)
        RETURN arm.name AS arm, pv.versionId AS version, pv.effectiveFrom AS effectiveFrom, p.productCode AS product, r.plannedDose AS plannedDose, r.doseUnit AS unit,
               r.unitsPerDay AS unitsPerDay, r.minCompliancePercent AS minCompliance, r.maxCompliancePercent AS maxCompliance
        ORDER BY effectiveFrom""", **p)
    doses = q("""MATCH (d:DoseAdministration)-[:DOSED_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (d)-[:DOSE_STATUS]->(st)
        OPTIONAL MATCH (d)-[:PRODUCT_GIVEN]->(p) OPTIONAL MATCH (d)-[:FROM_KIT]->(kit)
        RETURN d.doseStartOn AS startOn, d.doseEndOn AS endOn, st.code AS status, p.productCode AS product, d.doseAmount AS dose, d.doseUnit AS unit,
               kit.kitNumber AS kit, d.doseReason AS reason, d.key AS evidence
        ORDER BY startOn, evidence""", **p)
    kits = q("""MATCH (a:AccountabilityRecord)-[:ACCOUNTABILITY_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (a)-[:RECORD_OF_KIT]->(kit:DrugKit), (a)-[:ACCOUNTABILITY_TYPE]->(t)
        WITH kit, min(CASE t.code WHEN 'ACCT_DISPENSED' THEN a.recordedOn END) AS dispensedOn, sum(CASE t.code WHEN 'ACCT_DISPENSED' THEN a.units ELSE 0 END) AS dispensed,
             max(CASE t.code WHEN 'ACCT_RETURNED' THEN a.recordedOn END) AS returnedOn, sum(CASE t.code WHEN 'ACCT_RETURNED' THEN a.units ELSE 0 END) AS returned,
             sum(CASE t.code WHEN 'ACCT_LOST' THEN a.units ELSE 0 END) AS lost
        OPTIONAL MATCH (kit)-[:KIT_PRODUCT]->(p)
        RETURN kit.kitNumber AS kit, p.productCode AS product, kit.lotNumber AS lot, kit.expiresOn AS expiresOn, dispensedOn, dispensed, returnedOn, returned, lost,
               CASE WHEN returnedOn IS NULL THEN null ELSE dispensed - returned END AS used, duration.inDays(dispensedOn, returnedOn).days AS days, kit.key AS evidence
        ORDER BY dispensedOn, kit""", **p)
    for r in kits:
        reg = [x for x in plan if x["effectiveFrom"] and x["effectiveFrom"] <= r["dispensedOn"] and x["product"] == r["product"]] if r["dispensedOn"] else []
        due = r["days"] * reg[-1]["unitsPerDay"] if reg and r["days"] and reg[-1]["unitsPerDay"] else None
        r["unitsDue"] = due
        r["compliancePercent"] = (200 * r["used"] + due) // (2 * due) if due and r["used"] is not None else None
    return {"as_of": str(as_of()), "subject": f"{sj['studyId']}|{sj['subjectKey']}", "plan": plan, "doses": doses, "kits": kits,
            "note": "Compliance is units used divided by days between dispensing and return times units per day. It is blank until the kit is returned."}


@server.tool()
def drug_accountability(study: str | None = None, site: str | None = None, lot: str | None = None) -> dict:
    """Kits by site and product: received, dispensed, returned or lost, still with subjects, on the shelf, quarantined, expired on the
    shelf. Give a lot number to list every subject who received drug from it (for a recall). Shows treatment codes, so it unblinds."""
    st = resolve_study(study)
    if not st:
        return {"error": f"No study matching '{study}'."}
    rows = q("""MATCH (kit:DrugKit)-[:HELD_AT]->(site:Site), (kit)-[:KIT_PRODUCT]->(p) WHERE kit.key STARTS WITH 'KIT|' + $sid + '|' AND ($site IS NULL OR site.siteId = $site)
          AND ($lot IS NULL OR kit.lotNumber = $lot)
        CALL (kit) { OPTIONAL MATCH (a:AccountabilityRecord)-[:RECORD_OF_KIT]->(kit), (a)-[:ACCOUNTABILITY_TYPE]->(t) RETURN collect(t.code) AS types }
        WITH site, p, kit, 'ACCT_DISPENSED' IN types AS out, ('ACCT_RETURNED' IN types OR 'ACCT_LOST' IN types) AS back, 'ACCT_RECEIVED' IN types AS received,
             coalesce(kit.quarantinedOn <= $asOf, false) AND NOT coalesce(kit.releasedOn <= $asOf, false) AS held
        RETURN site.siteId AS site, p.productCode AS product, count(kit) AS kits, sum(CASE WHEN received THEN 1 ELSE 0 END) AS received,
               sum(CASE WHEN out THEN 1 ELSE 0 END) AS dispensed, sum(CASE WHEN out AND back THEN 1 ELSE 0 END) AS returnedOrLost,
               sum(CASE WHEN out AND NOT back THEN 1 ELSE 0 END) AS withSubjects, sum(CASE WHEN received AND NOT out THEN 1 ELSE 0 END) AS onShelf,
               sum(CASE WHEN held THEN 1 ELSE 0 END) AS quarantined, sum(CASE WHEN NOT out AND kit.expiresOn < $asOf THEN 1 ELSE 0 END) AS expiredOnShelf
        ORDER BY site, product""", sid=st["studyId"], site=site, lot=lot)
    out = {"as_of": str(as_of()), "study": st["studyId"], "lot": lot, "kits": sum(r["kits"] for r in rows), "bySiteAndProduct": rows,
           "note": "Use run_rule_checks for problems (kits dispensed when expired, quarantined, not received, to the wrong subject, or not returned)."}
    if lot:
        out["subjectsWithLot"] = q("""MATCH (kit:DrugKit {lotNumber: $lot})<-[:RECORD_OF_KIT]-(a:AccountabilityRecord)-[:ACCOUNTABILITY_TYPE]->(:AccountabilityType {code: 'ACCT_DISPENSED'}),
              (a)-[:ACCOUNTABILITY_SUBJECT]->(s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site)
        WHERE $site IS NULL OR site.siteId = $site
        RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, kit.kitNumber AS kit, a.recordedOn AS dispensedOn ORDER BY subject, kit""", sid=st["studyId"], site=site, lot=lot)
    return out


# ------------------------------------------------------------------ rules and free queries

def _checks():
    text = "\n".join((ROOT / "cypher" / f).read_text() for f in ("checks.cypher", "checks-keys.cypher"))
    return [x.strip() for x in re.split(r";\s*\n", text) if "MATCH" in x]


@server.tool()
def run_rule_checks(rule: str | None = None, limit: int = 25) -> dict:
    """Run the business rules (all, or one rule ID from describe_model) and return the problems found:
    a count per rule and up to `limit` examples each."""
    out, clean = {}, []
    for c in _checks():
        m = re.search(r"'([a-z0-9-]+)' AS rule", c)
        rid = m.group(1) if m else "?"
        if rule and rid != rule:
            continue
        rows = q(c)
        if rows:
            ex = sorted((dict(zip(("focus", "detail"), list(x.values())[2:4])) for x in rows), key=lambda e: (str(e.get("focus")), str(e.get("detail"))))
            out[rid] = {"severity": rows[0]["severity"], "count": len(rows),
                        "examples": [dict(t) for t in dict.fromkeys(tuple(e.items()) for e in ex)][:limit]}
        else:
            clean.append(rid)
    if rule and not out and not clean:
        return {"error": f"Unknown rule '{rule}'. See describe_model()."}
    return {"as_of": str(as_of()), "problems": out, "rulesWithNoProblems": clean}


WRITE = re.compile(r"\b(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|LOAD\s+CSV|CALL\s+db\.|CALL\s+apoc|FOREACH)\b", re.I)


@server.tool()
def read_query(cypher: str, limit: int = 200) -> dict:
    """Run a read-only Cypher query (no writes; runs in a read-only session) and return up to `limit` rows.
    Use $asOf for today's evaluation date. Call describe_model first."""
    if WRITE.search(cypher):
        return {"error": "Only read queries are allowed."}
    rows = q(cypher)
    return {"as_of": str(as_of()), "rows": rows[:limit], "truncated": len(rows) > limit}


if __name__ == "__main__":
    server.run()
