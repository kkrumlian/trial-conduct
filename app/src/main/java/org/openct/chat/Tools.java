package org.openct.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The read-only tools the model can call, shared by the chat page and the /mcp server, so Claude and ChatGPT
 * get the same answers from the same graph.
 */
public final class Tools {
    public static final String INSTRUCTIONS = """
            You are answering questions about clinical trial operations from a graph built on the Trial Conduct
            ontology: study design and the schedule of activities (visits, windows, forms), and conduct (subjects, consent,
            visits that happened, collected values, audit trail, deviations, queries), safety (adverse events, safety reports), and dosing
            (regimens, doses, kits, accountability).
            - Use the specific tools first (study_overview, schedule_of_activities, subject_timeline, visits_due, site_scorecard,
              explain_value, adverse_events, safety_reporting_status, deviation_log, subject_dosing, drug_accountability,
              run_rule_checks); use read_query only when none fits, and call describe_model before writing Cypher.
            - Base every statement on tool results and cite the evidence they return (subject keys, visit OIDs, item OIDs, keys).
            - Study day 0 is the subject's anchor (baseline) visit; windows are in days relative to it.
            - If the data doesn't show something, say so; don't guess. Subjects are pseudonymous; never try to re-identify them.
            - Dates are evaluated as of each tool result's as_of date: today for live studies, a fixed date for demo studies.""";

    private static final ObjectMapper M = new ObjectMapper();
    private static final Pattern WRITE = Pattern.compile(
            "\\b(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|LOAD\\s+CSV|CALL\\s+db\\.|CALL\\s+apoc|FOREACH)\\b", Pattern.CASE_INSENSITIVE);
    private final Db db;
    private final LocalDate asOf;
    private final String checksText;

    public Tools(Db db, LocalDate asOf) {
        this(db, asOf, resource("/cypher/checks.cypher") + "\n" + resource("/cypher/checks-keys.cypher"));
    }

    private Tools(Db db, LocalDate asOf, String checksText) {
        this.db = db;
        this.asOf = asOf;
        this.checksText = checksText;
    }

    /** The same tools evaluated as of another date (each study has its own: see Tenant.asOf). */
    public Tools at(LocalDate date) { return date == null || date.equals(asOf) ? this : new Tools(db, date, checksText); }

    public LocalDate asOf() { return asOf; }

    private static String resource(String path) {
        try (InputStream in = Tools.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("missing resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ helpers
    private List<Map<String, Object>> q(String cypher, Object... kv) {
        Map<String, Object> p = new HashMap<>();
        p.put("asOf", asOf);
        for (int i = 0; i < kv.length; i += 2) p.put((String) kv[i], kv[i + 1]);
        return db.read(cypher, p);
    }

    private Map<String, Object> one(String cypher, Object... kv) {
        List<Map<String, Object>> r = q(cypher, kv);
        return r.isEmpty() ? null : r.get(0);
    }

    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private Map<String, Object> err(String msg) { return obj("error", msg); }

    private String s(Map<String, Object> a, String k) {
        Object v = a.get(k);
        return v == null || String.valueOf(v).isBlank() ? null : String.valueOf(v);
    }

    private long n(Map<String, Object> a, String k, long dflt) {
        Object v = a.get(k);
        if (v instanceof Number num) return num.longValue();
        try { return v == null ? dflt : Long.parseLong(String.valueOf(v)); } catch (NumberFormatException e) { return dflt; }
    }

    private Map<String, Object> resolveStudy(String study) {
        return one("""
                MATCH (s:Study) WHERE $x IS NULL OR s.studyId = $x OR toLower(s.studyId) CONTAINS toLower($x) OR toLower(coalesce(s.title, '')) CONTAINS toLower($x)
                RETURN s.studyId AS studyId, s.title AS title
                ORDER BY EXISTS { MATCH (:StudySubject {studyId: s.studyId}) } DESC, s.studyId LIMIT 1""", "x", study);
    }

    private Map<String, Object> resolveSubject(String subject) {
        return one("""
                MATCH (s:StudySubject) WHERE s.subjectKey = $x OR s.studyId + '|' + s.subjectKey = $x
                RETURN s.studyId AS studyId, s.subjectKey AS subjectKey LIMIT 1""", "x", subject);
    }

    // ------------------------------------------------------------------ definitions for the OpenAI API
    public ArrayNode definitions() {
        ArrayNode tools = M.createArrayNode();
        def(tools, "describe_model", "What's in the graph: node labels with counts, relationship types, business rules and reference code lists. Call this before writing Cypher for read_query.");
        def(tools, "find", "Find studies, sites, subjects, visits, forms or items by ID, OID, subject key or name.",
                "text", "string", "ID, OID, subject key or part of a name", true, "limit", "integer", "Maximum matches (default 10)", false);
        def(tools, "study_overview", "A study's design and status: protocol versions (with effective dates), arms, epochs, sites, and subject counts by status and site.",
                "study", "string", "Study ID or part of the title; omit for the only/first study", false);
        def(tools, "schedule_of_activities", "The schedule of activities for a protocol version (default: the latest): each visit in order with its type, epoch, arm restriction, target day and allowed window relative to its reference visit, and the forms and activities done there.",
                "study", "string", "Study ID; omit for the first study", false, "version", "string", "Protocol version ID, e.g. v1; omit for the latest", false);
        def(tools, "subject_timeline", "One subject's story: status, site, arm, consents (and which protocol version), every visit with its date, study day and window (in or out), forms collected vs expected, adverse events, deviations, queries, and the visits due next.",
                "subject", "string", "Subject key, e.g. S01-1011", true);
        def(tools, "visits_due", "Visits that are overdue (window closed, no visit), due now (window open) or upcoming within days_ahead, for active subjects, optionally for one site. Overdue visits without a missed-visit deviation need follow-up.",
                "site", "string", "Site ID, e.g. S03; omit for all sites", false, "study", "string", "Study ID; omit for all", false,
                "days_ahead", "integer", "How far ahead to look for upcoming visits (default 14)", false);
        def(tools, "site_scorecard", "Per-site operational quality: subjects, visits, out-of-window visits, unreported deviations, missed visits, missing forms, open and aged queries, values changed without a reason, adverse events and deviations. Use it to compare sites.",
                "study", "string", "Study ID; omit for the first study", false);
        def(tools, "explain_value", "Everything about one collected value: the item definition (question, type, unit, range, allowed codes), the value, whether it's plausible, its audit trail (who changed it, when, why) and any queries on it.",
                "subject", "string", "Subject key", true, "visit", "string", "Visit OID, e.g. SE.W12", true, "item", "string", "Item OID, e.g. I.SYSBP", true);
        def(tools, "adverse_events", "Adverse events with severity, seriousness, causality, outcome, action taken, whether treatment-emergent, and linked deviations, for a study, site or subject, with counts by arm and term. Use safety_reporting_status for reporting deadlines.",
                "study", "string", "Study ID; omit for the first study", false, "site", "string", "Site ID, e.g. S03; omit for all sites", false,
                "subject", "string", "Subject key; omit for all subjects", false, "serious_only", "boolean", "Only serious events (default false)", false);
        def(tools, "safety_reporting_status", "Every serious adverse event with its reporting clock: when the site became aware, when the sponsor was first told (24 hours), whether it is a SUSAR, and when the regulator was due and told (7 days if fatal or life-threatening, else 15).",
                "study", "string", "Study ID; omit for the first study", false, "site", "string", "Site ID; omit for all sites", false);
        def(tools, "deviation_log", "Recorded protocol deviations: category, class (important or not), visit or adverse event concerned, dates, days open and corrective action, with counts. Deviations that should exist but don't come from run_rule_checks.",
                "study", "string", "Study ID; omit for the first study", false, "site", "string", "Site ID; omit for all sites", false);
        def(tools, "subject_dosing", "One subject's study drug: the planned regimen for their arm by protocol version, every dose given or missed, and each kit with units dispensed, returned and used and compliance against the regimen in force.",
                "subject", "string", "Subject key, e.g. S01-1011", true);
        def(tools, "drug_accountability", "Kits by site and product: received, dispensed, returned or lost, still with subjects, on the shelf, quarantined, expired on the shelf. Give a lot number to list every subject who received drug from it (for a recall). Shows treatment codes, so it unblinds.",
                "study", "string", "Study ID; omit for the first study", false, "site", "string", "Site ID; omit for all sites", false,
                "lot", "string", "Lot number, e.g. LOT-DS50-1; omit for all lots", false);
        def(tools, "run_rule_checks", "Run the business rules (all, or one rule ID from describe_model) and return the problems found: a count per rule and up to `limit` examples each.",
                "rule", "string", "Rule ID; omit for all rules", false, "study", "string", "Study ID; omit for all studies", false,
                "limit", "integer", "Examples per rule (default 25)", false);
        def(tools, "read_query", "Run a read-only Cypher query (no writes; the transaction is always rolled back) and return up to `limit` rows. Use $asOf for today's evaluation date. Call describe_model first.",
                "cypher", "string", "A read-only Cypher query", true, "limit", "integer", "Maximum rows (default 200)", false);
        return tools;
    }

    private static void def(ArrayNode tools, String name, String desc, Object... params) {
        ObjectNode fn = M.createObjectNode().put("name", name).put("description", desc);
        ObjectNode schema = fn.putObject("parameters").put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode req = schema.putArray("required");
        for (int i = 0; i < params.length; i += 4) {
            props.putObject((String) params[i]).put("type", (String) params[i + 1]).put("description", (String) params[i + 2]);
            if ((Boolean) params[i + 3]) req.add((String) params[i]);
        }
        tools.addObject().put("type", "function").set("function", fn);
    }

    // ------------------------------------------------------------------ dispatch
    public Map<String, Object> call(String name, Map<String, Object> a) {
        try {
            return switch (name) {
                case "describe_model" -> describeModel();
                case "find" -> find(s(a, "text"), n(a, "limit", 10));
                case "study_overview" -> studyOverview(s(a, "study"));
                case "schedule_of_activities" -> scheduleOfActivities(s(a, "study"), s(a, "version"));
                case "subject_timeline" -> subjectTimeline(s(a, "subject"));
                case "visits_due" -> visitsDue(s(a, "site"), s(a, "study"), n(a, "days_ahead", 14));
                case "site_scorecard" -> siteScorecard(s(a, "study"));
                case "explain_value" -> explainValue(s(a, "subject"), s(a, "visit"), s(a, "item"));
                case "adverse_events" -> adverseEvents(s(a, "study"), s(a, "site"), s(a, "subject"), Boolean.parseBoolean(String.valueOf(a.get("serious_only"))));
                case "safety_reporting_status" -> safetyReportingStatus(s(a, "study"), s(a, "site"));
                case "deviation_log" -> deviationLog(s(a, "study"), s(a, "site"));
                case "subject_dosing" -> subjectDosing(s(a, "subject"));
                case "drug_accountability" -> drugAccountability(s(a, "study"), s(a, "site"), s(a, "lot"));
                case "run_rule_checks" -> runRuleChecks(s(a, "rule"), s(a, "study"), n(a, "limit", 25));
                case "read_query" -> readQuery(s(a, "cypher"), n(a, "limit", 200));
                default -> err("Unknown tool " + name);
            };
        } catch (Exception e) {
            return err(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ discovery
    Map<String, Object> describeModel() {
        var labels = q("MATCH (n) UNWIND labels(n) AS l RETURN l AS label, count(*) AS nodes ORDER BY nodes DESC, label");
        var rels = q("MATCH ()-[r]->() RETURN type(r) AS type, count(*) AS n ORDER BY n DESC, type");
        var lists = q("MATCH (n:Reference) WITH [l IN labels(n) WHERE l <> 'Reference'][0] AS list, collect(n.code) AS codes RETURN list, codes ORDER BY list");
        List<Map<String, Object>> rules = new ArrayList<>();
        Matcher m = Pattern.compile("^// ([a-z0-9-]+): (.*)$", Pattern.MULTILINE).matcher(resource("/cypher/checks.cypher"));
        while (m.find()) rules.add(obj("id", m.group(1), "title", m.group(2)));
        return obj("as_of", asOf.toString(), "labels", labels, "relationship_types", rels, "reference_lists", lists, "rules", rules,
                "tips", List.of(
                        "Design: (:Study)-[:HAS_PROTOCOL_VERSION]->(:ProtocolVersion)<-[:IN_PROTOCOL_VERSION]-(:PlannedVisit {oid})",
                        "Timing: (:TimingConstraint {targetOffsetDays, earliestOffsetDays, latestOffsetDays})-[:CONSTRAINS]->(visit), -[:RELATIVE_TO]->(anchor visit)",
                        "Conduct: (:VisitOccurrence {visitDate, studyDay})-[:FOR_SUBJECT]->(:StudySubject {studyId, subjectKey}); -[:OCCURRENCE_OF]->(:PlannedVisit)",
                        "Data: (:FormInstance)-[:COLLECTED_AT]->(visit occurrence); (:FormInstance)-[:HAS_ITEM_VALUE]->(:ItemValue {value})-[:VALUE_FOR]->(:ItemDefinition {oid})",
                        "Safety: (:AdverseEvent {preferredTerm, startedOn, serious, awareOn})-[:EXPERIENCED_BY]->(subject); (:SafetyReport {submittedOn})-[:REPORT_OF]->(event); (:ProtocolDeviation)-[:RELATED_ADVERSE_EVENT]->(event)",
                        "Dosing: (:DoseAdministration {doseStartOn, doseAmount})-[:DOSED_SUBJECT]->(subject), -[:PRODUCT_GIVEN]->(:InvestigationalProduct); (:AccountabilityRecord {units, recordedOn})-[:RECORD_OF_KIT]->(:DrugKit {kitNumber, lotNumber})",
                        "Reference nodes are matched by code, e.g. (:SubjectStatus {code:'ENROLLED'})"));
    }

    Map<String, Object> find(String text, long limit) {
        if (text == null) return err("Give some text to search for.");
        var rows = q("""
                MATCH (n) WHERE NOT n:Reference AND (n.studyId = $t OR n.siteId = $t OR n.subjectKey = $t OR n.oid = $t OR n.key = $t
                  OR toLower(coalesce(n.name, '')) CONTAINS toLower($t))
                RETURN labels(n) AS labels, n.name AS name, coalesce(n.subjectKey, n.oid, n.siteId, n.studyId, n.key) AS id,
                       n.studyId AS studyId ORDER BY CASE WHEN id = $t THEN 0 ELSE 1 END, id, name LIMIT $limit""", "t", text, "limit", limit);
        return obj("as_of", asOf.toString(), "matches", rows);
    }

    // ------------------------------------------------------------------ design
    Map<String, Object> studyOverview(String study) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'. Try find().");
        Object sid = st.get("studyId");
        var versions = q("""
                MATCH (s:Study {studyId: $sid})-[:HAS_PROTOCOL_VERSION]->(p) OPTIONAL MATCH (p)-[:SUPERSEDES]->(old)
                RETURN p.versionId AS version, p.effectiveFrom AS effectiveFrom, old.versionId AS supersedes ORDER BY effectiveFrom""", "sid", sid);
        var arms = q("MATCH (:Study {studyId: $sid})-[:HAS_ARM]->(a) RETURN a.oid AS oid, a.name AS name ORDER BY oid", "sid", sid);
        var epochs = q("MATCH (:Study {studyId: $sid})-[:HAS_EPOCH]->(e) OPTIONAL MATCH (e)-[:EPOCH_TYPE]->(t) OPTIONAL MATCH (v:PlannedVisit)-[:IN_EPOCH]->(e) WITH e, t, min(v.orderNumber) AS firstVisit RETURN e.oid AS oid, e.name AS name, t.code AS type ORDER BY coalesce(e.orderNumber, firstVisit, 999), oid", "sid", sid);
        var byStatus = q("MATCH (s:StudySubject {studyId: $sid})-[:SUBJECT_STATUS]->(st) RETURN st.code AS status, count(*) AS subjects ORDER BY subjects DESC", "sid", sid);
        var bySite = q("""
                MATCH (s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site), (s)-[:SUBJECT_STATUS]->(st)
                RETURN site.siteId AS site, site.name AS name, count(*) AS subjects,
                       sum(CASE WHEN st.code IN ['ENROLLED','COMPLETED','WITHDRAWN'] THEN 1 ELSE 0 END) AS randomized,
                       sum(CASE WHEN st.code = 'SCREEN_FAILED' THEN 1 ELSE 0 END) AS screenFailed ORDER BY site""", "sid", sid);
        return obj("as_of", asOf.toString(), "study", st, "protocolVersions", versions, "arms", arms, "epochs", epochs,
                "subjectsByStatus", byStatus, "subjectsBySite", bySite);
    }

    Map<String, Object> scheduleOfActivities(String study, String version) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'. Try find().");
        var pv = one("""
                MATCH (:Study {studyId: $sid})-[:HAS_PROTOCOL_VERSION]->(p) WHERE $v IS NULL OR p.versionId = $v
                RETURN p.versionId AS version, p.effectiveFrom AS effectiveFrom ORDER BY p.effectiveFrom DESC LIMIT 1""",
                "sid", st.get("studyId"), "v", version);
        if (pv == null) return err("No protocol version '" + version + "' in " + st.get("studyId") + ".");
        var visits = q("""
                MATCH (v:PlannedVisit)-[:IN_PROTOCOL_VERSION]->(:ProtocolVersion {key: 'PV|' + $sid + '|' + $v})
                OPTIONAL MATCH (v)-[:VISIT_TYPE]->(vt) OPTIONAL MATCH (v)-[:IN_EPOCH]->(ep)
                OPTIONAL MATCH (t:TimingConstraint)-[:CONSTRAINS]->(v) OPTIONAL MATCH (t)-[:RELATIVE_TO]->(r)
                CALL (v) { OPTIONAL MATCH (v)-[:FOR_ARM]->(a) WITH a ORDER BY a.oid RETURN collect(a.oid) AS arms }
                CALL (v) { OPTIONAL MATCH (v)-[:EXPECTS_FORM]->(f) WITH f ORDER BY f.oid RETURN collect(f.oid) AS forms }
                CALL (v) { OPTIONAL MATCH (sa:ScheduledActivity)-[:AT_VISIT]->(v), (sa)-[:OF_ACTIVITY]->(act) WITH act ORDER BY act.name RETURN collect(act.name) AS activities }
                RETURN v.oid AS visit, v.name AS name, vt.code AS type, ep.name AS epoch, coalesce(v.isAnchor, false) AS anchor,
                       t.targetOffsetDays AS targetDay, t.earliestOffsetDays AS windowFrom, t.latestOffsetDays AS windowTo, r.oid AS relativeTo,
                       arms AS onlyForArms, forms, activities
                ORDER BY coalesce(v.orderNumber, 999), visit""", "sid", st.get("studyId"), "v", pv.get("version"));
        return obj("as_of", asOf.toString(), "study", st.get("studyId"), "protocolVersion", pv, "visits", visits,
                "note", "Days are relative to the anchor visit (day 0). A visit with no onlyForArms applies to every arm.");
    }

    // ------------------------------------------------------------------ subjects
    List<Map<String, Object>> due(String sid, String site, String subject, long horizon) {
        return q("""
                MATCH (s:StudySubject)-[:SUBJECT_STATUS]->(:SubjectStatus {code: 'ENROLLED'})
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
                ORDER BY windowCloses, subject, visit""", "sid", sid, "site", site, "subject", subject, "h", horizon);
    }

    Map<String, Object> subjectTimeline(String subject) {
        var sj = resolveSubject(subject);
        if (sj == null) return err("No subject '" + subject + "'. Use the subject key, e.g. 'S01-1001'.");
        Object sid = sj.get("studyId"), k = sj.get("subjectKey");
        var head = one("""
                MATCH (s:StudySubject {studyId: $sid, subjectKey: $k}) OPTIONAL MATCH (s)-[:SUBJECT_STATUS]->(st)
                OPTIONAL MATCH (s)-[:ENROLLED_AT]->(site) OPTIONAL MATCH (s)-[:ASSIGNED_ARM]->(arm)
                RETURN s.studyId + '|' + s.subjectKey AS subject, st.code AS status, site.siteId AS site, arm.name AS arm,
                       s.screenedOn AS screenedOn, s.referenceStartDate AS day0, s.withdrawnOn AS withdrawnOn""", "sid", sid, "k", k);
        var consents = q("""
                MATCH (c:InformedConsent)-[:CONSENT_OF]->(:StudySubject {studyId: $sid, subjectKey: $k}), (c)-[:CONSENTED_VERSION]->(p)
                RETURN p.versionId AS version, c.signedOn AS signedOn ORDER BY signedOn""", "sid", sid, "k", k);
        var visits = q("""
                MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v)
                OPTIONAL MATCH (o)-[:VISIT_STATUS]->(vs) OPTIONAL MATCH (t:TimingConstraint)-[:CONSTRAINS]->(v)
                CALL (o, v) { OPTIONAL MATCH (v)-[:EXPECTS_FORM]->(f) WHERE NOT EXISTS { MATCH (fi:FormInstance)-[:COLLECTED_AT]->(o) WHERE (fi)-[:INSTANCE_OF]->(f) }
                              WITH f ORDER BY f.oid RETURN collect(f.oid) AS missingForms }
                CALL (o) { OPTIONAL MATCH (d:ProtocolDeviation)-[:RELATED_VISIT]->(o) OPTIONAL MATCH (d)-[:DEVIATION_CATEGORY]->(dc) WITH dc ORDER BY dc.code RETURN collect(dc.code) AS deviations }
                RETURN v.oid AS visit, o.repeatKey AS repeat, o.visitDate AS date, o.studyDay AS studyDay, vs.code AS status,
                       t.earliestOffsetDays AS windowFrom, t.latestOffsetDays AS windowTo,
                       CASE WHEN t IS NULL OR o.studyDay IS NULL THEN null ELSE o.studyDay >= t.earliestOffsetDays AND o.studyDay <= t.latestOffsetDays END AS inWindow,
                       missingForms, deviations, o.key AS evidence
                ORDER BY date, visit, repeat""", "sid", sid, "k", k);
        var devs = q("""
                MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(:StudySubject {studyId: $sid, subjectKey: $k}), (d)-[:DEVIATION_CATEGORY]->(c)
                OPTIONAL MATCH (d)-[:RELATED_PLANNED_VISIT]->(pv) OPTIONAL MATCH (d)-[:RELATED_VISIT]->(o)-[:OCCURRENCE_OF]->(ov)
                OPTIONAL MATCH (d)-[:DEVIATION_CLASS]->(k) OPTIONAL MATCH (d)-[:RELATED_ADVERSE_EVENT]->(a)
                RETURN c.code AS category, k.code AS class, a.key AS adverseEvent, d.occurredOn AS occurredOn, d.resolvedOn AS resolvedOn, coalesce(ov.oid, pv.oid) AS visit, d.reportedOn AS reportedOn, d.text AS text, d.key AS evidence ORDER BY occurredOn, evidence""", "sid", sid, "k", k);
        var queries = q("""
                MATCH (qy:DataQuery)-[:RAISED_ON]->(iv)-[:VALUE_FOR]->(i), (qy)-[:QUERY_STATUS]->(st), (fi:FormInstance)-[:HAS_ITEM_VALUE]->(iv),
                      (fi)-[:COLLECTED_AT]->(o)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v)
                RETURN qy.key AS query, st.code AS status, v.oid AS visit, i.oid AS item, iv.value AS value, qy.openedOn AS openedOn,
                       duration.inDays(qy.openedOn, coalesce(qy.closedOn, $asOf)).days AS daysOpen ORDER BY openedOn, query""", "sid", sid, "k", k);
        return obj("as_of", asOf.toString(), "subject", head, "consents", consents, "visits", visits, "adverseEvents", adverseEventRows(sid, null, k, false), "deviations", devs,
                "queries", queries, "nextVisits", due(String.valueOf(sid), null, String.valueOf(k), 60));
    }

    Map<String, Object> visitsDue(String site, String study, long daysAhead) {
        Map<String, Object> st = study != null ? resolveStudy(study) : null;
        var rows = due(st != null ? (String) st.get("studyId") : null, site, null, daysAhead);
        Map<String, Long> summary = new LinkedHashMap<>();
        for (var r : rows) summary.merge(String.valueOf(r.get("status")), 1L, Long::sum);
        return obj("as_of", asOf.toString(), "site", site, "summary", summary, "visits", rows.subList(0, Math.min(200, rows.size())),
                "truncated", rows.size() > 200);
    }

    // ------------------------------------------------------------------ data quality
    Map<String, Object> siteScorecard(String study) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'.");
        var rows = q("""
                MATCH (site:Site)<-[:ENROLLED_AT]-(s:StudySubject {studyId: $sid})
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
                ORDER BY site""", "sid", st.get("studyId"));
        Map<Object, Long> overdue = new HashMap<>();
        for (var r : due((String) st.get("studyId"), null, null, 0)) {
            if ("overdue".equals(r.get("status")) && !Boolean.TRUE.equals(r.get("missedVisitReported"))) overdue.merge(r.get("site"), 1L, Long::sum);
        }
        for (var r : rows) r.put("missedVisitsUnreported", overdue.getOrDefault(r.get("site"), 0L));
        return obj("as_of", asOf.toString(), "study", st.get("studyId"), "sites", rows,
                "note", "Out-of-window counts use visits timed from the anchor visit. Run run_rule_checks for the full rule set.");
    }

    Map<String, Object> explainValue(String subject, String visit, String item) {
        var sj = resolveSubject(subject);
        if (sj == null) return err("No subject '" + subject + "'.");
        var rows = q("""
                MATCH (o:VisitOccurrence)-[:FOR_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (o)-[:OCCURRENCE_OF]->(v {oid: $visit}),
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
                       audit, queries, iv.key AS evidence""", "sid", sj.get("studyId"), "k", sj.get("subjectKey"), "visit", visit, "item", item);
        if (rows.isEmpty()) return err("No value for " + item + " at " + visit + " for " + subject + ". Check subject_timeline for the visits and forms collected.");
        return obj("as_of", asOf.toString(), "subject", sj.get("studyId") + "|" + sj.get("subjectKey"), "visit", visit, "values", rows);
    }

    // ------------------------------------------------------------------ safety and deviations
    private List<Map<String, Object>> adverseEventRows(Object sid, String site, Object subject, boolean serious) {
        return q("""
                MATCH (a:AdverseEvent)-[:EXPERIENCED_BY]->(s:StudySubject)-[:ENROLLED_AT]->(site)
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
                ORDER BY startedOn, evidence""", "sid", sid, "site", site, "subject", subject, "serious", serious);
    }

    private static Map<String, Long> tally(List<Map<String, Object>> rows, String field) {
        Map<String, Long> out = new TreeMap<>();
        for (var r : rows) out.merge(r.get(field) == null ? "none" : String.valueOf(r.get(field)), 1L, Long::sum);
        return out;
    }

    private static long countTrue(List<Map<String, Object>> rows, String field) {
        return rows.stream().filter(r -> Boolean.TRUE.equals(r.get(field))).count();
    }

    Map<String, Object> adverseEvents(String study, String site, String subject, boolean seriousOnly) {
        var st = resolveStudy(study);
        var sj = subject == null ? null : resolveSubject(subject);
        if (st == null) return err("No study matching '" + study + "'.");
        if (subject != null && sj == null) return err("No subject '" + subject + "'.");
        Object sid = sj != null ? sj.get("studyId") : st.get("studyId");
        var rows = adverseEventRows(sid, site, sj != null ? sj.get("subjectKey") : null, seriousOnly);
        return obj("as_of", asOf.toString(), "study", sid, "total", rows.size(), "serious", countTrue(rows, "serious"),
                "treatmentEmergent", countTrue(rows, "treatmentEmergent"), "byArm", tally(rows, "arm"), "byTerm", tally(rows, "term"),
                "events", rows.subList(0, Math.min(100, rows.size())), "truncated", rows.size() > 100,
                "note", "Treatment-emergent means started on or after the subject's day 0. Severity (intensity) and seriousness are different things.");
    }

    Map<String, Object> safetyReportingStatus(String study, String site) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'.");
        var rows = q("""
                MATCH (a:AdverseEvent {serious: true})-[:EXPERIENCED_BY]->(s:StudySubject)-[:ENROLLED_AT]->(site)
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
                ORDER BY awareOn, evidence""", "sid", st.get("studyId"), "site", site);
        var susars = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("susar"))).toList();
        return obj("as_of", asOf.toString(), "study", st.get("studyId"), "seriousEvents", rows.size(), "sponsor", tally(rows, "sponsorStatus"),
                "susars", susars.size(), "regulator", tally(susars, "regulatorStatus"), "events", rows,
                "note", "Dates carry no time, so a report the next calendar day counts as within 24 hours. The regulator's clock starts when the sponsor was first told.");
    }

    Map<String, Object> deviationLog(String study, String site) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'.");
        var rows = q("""
                MATCH (d:ProtocolDeviation)-[:DEVIATION_OF]->(s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site), (d)-[:DEVIATION_CATEGORY]->(c)
                WHERE $site IS NULL OR site.siteId = $site
                OPTIONAL MATCH (d)-[:DEVIATION_CLASS]->(k) OPTIONAL MATCH (d)-[:RELATED_ADVERSE_EVENT]->(a)
                OPTIONAL MATCH (d)-[:RELATED_PLANNED_VISIT]->(pv) OPTIONAL MATCH (d)-[:RELATED_VISIT]->(o)-[:OCCURRENCE_OF]->(ov)
                RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, c.code AS category, k.code AS class, coalesce(ov.oid, pv.oid) AS visit,
                       a.key AS adverseEvent, d.occurredOn AS occurredOn, d.reportedOn AS reportedOn, d.resolvedOn AS resolvedOn,
                       CASE WHEN d.resolvedOn IS NULL THEN duration.inDays(d.reportedOn, $asOf).days END AS daysOpen, d.text AS text,
                       d.correctiveAction AS correctiveAction, d.key AS evidence
                ORDER BY reportedOn, evidence""", "sid", st.get("studyId"), "site", site);
        return obj("as_of", asOf.toString(), "study", st.get("studyId"), "total", rows.size(), "byClass", tally(rows, "class"), "byCategory", tally(rows, "category"),
                "open", rows.stream().filter(r -> r.get("resolvedOn") == null).count(), "deviations", rows.subList(0, Math.min(100, rows.size())),
                "truncated", rows.size() > 100);
    }

    // ------------------------------------------------------------------ dosing and drug accountability
    Map<String, Object> subjectDosing(String subject) {
        var sj = resolveSubject(subject);
        if (sj == null) return err("No subject '" + subject + "'.");
        Object sid = sj.get("studyId"), k = sj.get("subjectKey");
        var plan = q("""
                MATCH (s:StudySubject {studyId: $sid, subjectKey: $k})-[:ASSIGNED_ARM]->(arm)<-[:REGIMEN_FOR_ARM]-(r:DosingRegimen)-[:REGIMEN_IN_VERSION]->(pv), (r)-[:REGIMEN_PRODUCT]->(p)
                RETURN arm.name AS arm, pv.versionId AS version, pv.effectiveFrom AS effectiveFrom, p.productCode AS product, r.plannedDose AS plannedDose, r.doseUnit AS unit,
                       r.unitsPerDay AS unitsPerDay, r.minCompliancePercent AS minCompliance, r.maxCompliancePercent AS maxCompliance
                ORDER BY effectiveFrom""", "sid", sid, "k", k);
        var doses = q("""
                MATCH (d:DoseAdministration)-[:DOSED_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (d)-[:DOSE_STATUS]->(st)
                OPTIONAL MATCH (d)-[:PRODUCT_GIVEN]->(p) OPTIONAL MATCH (d)-[:FROM_KIT]->(kit)
                RETURN d.doseStartOn AS startOn, d.doseEndOn AS endOn, st.code AS status, p.productCode AS product, d.doseAmount AS dose, d.doseUnit AS unit,
                       kit.kitNumber AS kit, d.doseReason AS reason, d.key AS evidence
                ORDER BY startOn, evidence""", "sid", sid, "k", k);
        var kits = q("""
                MATCH (a:AccountabilityRecord)-[:ACCOUNTABILITY_SUBJECT]->(:StudySubject {studyId: $sid, subjectKey: $k}), (a)-[:RECORD_OF_KIT]->(kit:DrugKit), (a)-[:ACCOUNTABILITY_TYPE]->(t)
                WITH kit, min(CASE t.code WHEN 'ACCT_DISPENSED' THEN a.recordedOn END) AS dispensedOn, sum(CASE t.code WHEN 'ACCT_DISPENSED' THEN a.units ELSE 0 END) AS dispensed,
                     max(CASE t.code WHEN 'ACCT_RETURNED' THEN a.recordedOn END) AS returnedOn, sum(CASE t.code WHEN 'ACCT_RETURNED' THEN a.units ELSE 0 END) AS returned,
                     sum(CASE t.code WHEN 'ACCT_LOST' THEN a.units ELSE 0 END) AS lost
                OPTIONAL MATCH (kit)-[:KIT_PRODUCT]->(p)
                RETURN kit.kitNumber AS kit, p.productCode AS product, kit.lotNumber AS lot, kit.expiresOn AS expiresOn, dispensedOn, dispensed, returnedOn, returned, lost,
                       CASE WHEN returnedOn IS NULL THEN null ELSE dispensed - returned END AS used, duration.inDays(dispensedOn, returnedOn).days AS days, kit.key AS evidence
                ORDER BY dispensedOn, kit""", "sid", sid, "k", k);
        for (var r : kits) {
            Long due = null;
            for (var x : plan) { // ordered by effective date, so the last match is the regimen in force
                if (r.get("dispensedOn") == null || x.get("effectiveFrom") == null || !Objects.equals(x.get("product"), r.get("product"))) continue;
                if (String.valueOf(x.get("effectiveFrom")).compareTo(String.valueOf(r.get("dispensedOn"))) > 0) continue;
                due = r.get("days") instanceof Number d && x.get("unitsPerDay") instanceof Number u && d.longValue() * u.longValue() != 0 ? d.longValue() * u.longValue() : null;
            }
            r.put("unitsDue", due);
            r.put("compliancePercent", due != null && r.get("used") instanceof Number u ? Math.floorDiv(200 * u.longValue() + due, 2 * due) : null);
        }
        return obj("as_of", asOf.toString(), "subject", sid + "|" + k, "plan", plan, "doses", doses, "kits", kits,
                "note", "Compliance is units used divided by days between dispensing and return times units per day. It is blank until the kit is returned.");
    }

    Map<String, Object> drugAccountability(String study, String site, String lot) {
        var st = resolveStudy(study);
        if (st == null) return err("No study matching '" + study + "'.");
        var rows = q("""
                MATCH (kit:DrugKit)-[:HELD_AT]->(site:Site), (kit)-[:KIT_PRODUCT]->(p) WHERE kit.key STARTS WITH 'KIT|' + $sid + '|' AND ($site IS NULL OR site.siteId = $site)
                  AND ($lot IS NULL OR kit.lotNumber = $lot)
                CALL (kit) { OPTIONAL MATCH (a:AccountabilityRecord)-[:RECORD_OF_KIT]->(kit), (a)-[:ACCOUNTABILITY_TYPE]->(t) RETURN collect(t.code) AS types }
                WITH site, p, kit, 'ACCT_DISPENSED' IN types AS out, ('ACCT_RETURNED' IN types OR 'ACCT_LOST' IN types) AS back, 'ACCT_RECEIVED' IN types AS received,
                     coalesce(kit.quarantinedOn <= $asOf, false) AND NOT coalesce(kit.releasedOn <= $asOf, false) AS held
                RETURN site.siteId AS site, p.productCode AS product, count(kit) AS kits, sum(CASE WHEN received THEN 1 ELSE 0 END) AS received,
                       sum(CASE WHEN out THEN 1 ELSE 0 END) AS dispensed, sum(CASE WHEN out AND back THEN 1 ELSE 0 END) AS returnedOrLost,
                       sum(CASE WHEN out AND NOT back THEN 1 ELSE 0 END) AS withSubjects, sum(CASE WHEN received AND NOT out THEN 1 ELSE 0 END) AS onShelf,
                       sum(CASE WHEN held THEN 1 ELSE 0 END) AS quarantined, sum(CASE WHEN NOT out AND kit.expiresOn < $asOf THEN 1 ELSE 0 END) AS expiredOnShelf
                ORDER BY site, product""", "sid", st.get("studyId"), "site", site, "lot", lot);
        var out = obj("as_of", asOf.toString(), "study", st.get("studyId"), "lot", lot, "kits", rows.stream().mapToLong(r -> ((Number) r.get("kits")).longValue()).sum(),
                "bySiteAndProduct", rows,
                "note", "Use run_rule_checks for problems (kits dispensed when expired, quarantined, not received, to the wrong subject, or not returned).");
        if (lot != null) out.put("subjectsWithLot", q("""
                MATCH (kit:DrugKit {lotNumber: $lot})<-[:RECORD_OF_KIT]-(a:AccountabilityRecord)-[:ACCOUNTABILITY_TYPE]->(:AccountabilityType {code: 'ACCT_DISPENSED'}),
                      (a)-[:ACCOUNTABILITY_SUBJECT]->(s:StudySubject {studyId: $sid})-[:ENROLLED_AT]->(site)
                WHERE $site IS NULL OR site.siteId = $site
                RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, kit.kitNumber AS kit, a.recordedOn AS dispensedOn ORDER BY subject, kit""", "sid", st.get("studyId"), "site", site, "lot", lot));
        return out;
    }

    // ------------------------------------------------------------------ rules and free queries
    /** One row of a rule check: the problem (rule + focus) and the keys of the other records the rule matched. */
    record Hit(String rule, String severity, String focus, String detail, List<String> evidence) { }

    /** Runs every rule (or one) as of this Tools' date and returns every row, in a stable order. Null if the rule is unknown. */
    /** Threads for running the rules; each rule is one read-only query, so they can run side by side. */
    static final int RULE_THREADS = Math.max(1, Integer.parseInt(App.env("RULE_THREADS", String.valueOf(Runtime.getRuntime().availableProcessors()))));
    private static final java.util.concurrent.ExecutorService RULE_POOL = java.util.concurrent.Executors.newFixedThreadPool(RULE_THREADS, r -> {
        Thread t = new Thread(r, "rules");
        t.setDaemon(true);
        return t;
    });

    List<Hit> ruleHits(String rule) {
        List<String[]> checks = new ArrayList<>();   // {rule id, cypher}
        for (String c : checksText.split(";\\s*\\n")) {
            if (!c.contains("MATCH")) continue;
            Matcher m = Pattern.compile("'([a-z0-9-]+)' AS rule").matcher(c);
            String rid = m.find() ? m.group(1) : "?";
            if (rule != null && !rid.equals(rule)) continue;
            checks.add(new String[]{rid, c.strip()});
        }
        if (rule != null && checks.isEmpty()) return null;
        List<java.util.concurrent.Future<List<Hit>>> parts = new ArrayList<>();
        for (String[] c : checks) parts.add(RULE_POOL.submit(() -> hitsOf(c[0], c[1])));
        List<Hit> out = new ArrayList<>();
        try {
            for (var f : parts) out.addAll(f.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while running the rules", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
        }
        out.sort(Comparator.comparing(Hit::rule).thenComparing(h -> String.valueOf(h.focus())).thenComparing(h -> String.valueOf(h.detail())));
        return out;
    }

    private List<Hit> hitsOf(String rid, String cypher) {
        List<Hit> out = new ArrayList<>();
        for (var r : q(cypher)) {
            List<Object> vals = new ArrayList<>(r.values());   // by name, with the column order as a fallback
            Object focus = r.containsKey("focus") ? r.get("focus") : vals.size() > 2 ? vals.get(2) : null;
            Object detail = r.containsKey("detail") ? r.get("detail") : vals.size() > 3 ? vals.get(3) : null;
            List<String> ev = new ArrayList<>();
            if (r.get("evidence") instanceof Collection<?> e) for (Object x : e) if (x != null) ev.add(String.valueOf(x));
            out.add(new Hit(rid, String.valueOf(r.get("severity")), focus == null ? null : String.valueOf(focus),
                    detail == null ? null : String.valueOf(detail), ev));
        }
        return out;
    }

    private static volatile Map<String, String> titles;

    /** Each rule's title, from the comment line above it in checks.cypher. */
    static Map<String, String> ruleTitles() {
        if (titles == null) {
            Map<String, String> m = new LinkedHashMap<>();
            Matcher x = Pattern.compile("^// ([a-z0-9-]+): (.*)$", Pattern.MULTILINE).matcher(resource("/cypher/checks.cypher"));
            while (x.find()) m.put(x.group(1), x.group(2));
            m.put("missing-business-key", "Record with no complete business key");
            titles = m;
        }
        return titles;
    }

    /** The study IDs in the graph. */
    List<String> studyIds() {
        List<String> out = new ArrayList<>();
        for (var r : q("MATCH (s:Study) RETURN s.studyId AS id ORDER BY id")) out.add(String.valueOf(r.get("id")));
        return out;
    }

    Map<String, Object> runRuleChecks(String rule, String study, long limit) {
        String sid = null;
        if (study != null) {
            var st = resolveStudy(study);
            if (st == null) return err("No study matches '" + study + "'.");
            sid = String.valueOf(st.get("studyId"));
        }
        List<Hit> hits = ruleHits(rule);
        if (hits == null) return err("Unknown rule '" + rule + "'. See describe_model().");
        List<String> studies = studyIds();
        Map<String, List<Hit>> byRule = new LinkedHashMap<>();
        for (String c : checksText.split(";\\s*\\n")) {   // every rule, in file order, so clean rules are listed too
            Matcher m = Pattern.compile("'([a-z0-9-]+)' AS rule").matcher(c);
            if (c.contains("MATCH") && m.find() && (rule == null || m.group(1).equals(rule))) byRule.put(m.group(1), new ArrayList<>());
        }
        for (Hit h : hits)
            if (sid == null || sid.equals(Findings.studyOf(h.focus(), h.evidence(), studies))) byRule.get(h.rule()).add(h);
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> clean = new ArrayList<>();
        for (var e : byRule.entrySet()) {
            // one problem per focus and detail (a rule can match the same problem through several records)
            LinkedHashSet<Map<String, Object>> ex = new LinkedHashSet<>();
            for (Hit h : e.getValue()) ex.add(obj("focus", h.focus(), "detail", h.detail()));
            if (ex.isEmpty()) { clean.add(e.getKey()); continue; }
            out.put(e.getKey(), obj("severity", e.getValue().get(0).severity(), "count", ex.size(), "examples", ex.stream().limit(limit).toList()));
        }
        Map<String, Object> res = obj("as_of", asOf.toString());
        if (sid != null) res.put("study", sid);
        res.put("problems", out);
        res.put("rulesWithNoProblems", clean);
        return res;
    }

    Map<String, Object> readQuery(String cypher, long limit) {
        if (cypher == null) return err("Give a Cypher query.");
        if (WRITE.matcher(cypher).find()) return err("Only read queries are allowed.");
        var rows = q(cypher);
        return obj("as_of", asOf.toString(), "rows", rows.subList(0, (int) Math.min(limit, rows.size())), "truncated", rows.size() > limit);
    }
}
