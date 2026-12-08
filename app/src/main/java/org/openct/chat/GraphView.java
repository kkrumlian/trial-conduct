package org.openct.chat;

import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;

/**
 * A subject's neighbourhood in the graph plus each finding as the exact path of nodes and relationships that
 * proves it, so the page can replay the traversal hop by hop.
 */
public final class GraphView {
    private final Db db;
    private final LocalDate asOf;
    private final Tools tools;
    /** Each study's evaluation date (today for live studies, a fixed date for the demo); see {@link Tenant#asOf}. */
    private final Function<String, LocalDate> asOfFor;

    public GraphView(Db db, Function<String, LocalDate> asOfFor, Tools tools) {
        this(db, null, tools, asOfFor);
    }

    private GraphView(Db db, LocalDate asOf, Tools tools, Function<String, LocalDate> asOfFor) {
        this.db = db;
        this.asOf = asOf;
        this.tools = tools;
        this.asOfFor = asOfFor;
    }

    private Map<String, Object> p(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        m.put("asOf", asOf);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static final String S = "(s:StudySubject {studyId: $sid, subjectKey: $k})";

    public Map<String, Object> subject(String subject) { return subject(subject, null); }

    /** As {@link #subject(String)}, looking the subject up only in {@code study} when it is given. */
    public Map<String, Object> subject(String subject, String study) {
        if (subject == null || subject.isBlank()) return Map.of("error", "Give a subject key.");
        String find = """
                MATCH (s:StudySubject) WHERE (s.subjectKey = $x OR s.studyId + '|' + s.subjectKey = $x) AND ($study IS NULL OR s.studyId = $study)
                RETURN s.studyId AS sid, s.subjectKey AS k ORDER BY sid LIMIT 1""";
        var sj = db.read(find, p("x", subject, "study", study));
        if (sj.isEmpty() && study != null) {
            var elsewhere = db.read(find, p("x", subject, "study", null));
            if (!elsewhere.isEmpty()) return Map.of("error", "Subject '" + subject + "' is in study " + elsewhere.get(0).get("sid") + ", not " + study + ". Switch the study at the top to see it.");
        }
        if (sj.isEmpty()) return Map.of("error", "No subject '" + subject + "'" + (study != null ? " in " + study : "") + ".");
        Object sid = sj.get(0).get("sid"), k = sj.get(0).get("k");
        LocalDate d = asOfFor.apply(String.valueOf(sid));
        return new GraphView(db, d, tools.at(d), asOfFor).neighbourhood(sid, k);
    }

    /** The subject's neighbourhood and findings, as of this view's date. */
    private Map<String, Object> neighbourhood(Object sid, Object k) {
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>(), rels = new LinkedHashMap<>();
        var params = p("sid", sid, "k", k);
        // the neighbourhood: site, arm, study and its protocol versions, consents, visits -> planned visits -> timing -> anchor, deviations
        db.readGraph("MATCH x = " + S + "-[:ENROLLED_AT|ASSIGNED_ARM|IN_STUDY]->() RETURN x", params, nodes, rels);
        db.readGraph("MATCH " + S + "-[:IN_STUDY]->(st) MATCH x = (st)-[:HAS_PROTOCOL_VERSION]->(pv) OPTIONAL MATCH y = (pv)-[:SUPERSEDES]->() RETURN x, y", params, nodes, rels);
        db.readGraph("MATCH x = (c:InformedConsent)-[:CONSENT_OF]->" + S + " MATCH y = (c)-[:CONSENTED_VERSION]->() RETURN x, y", params, nodes, rels);
        db.readGraph("""
                MATCH x = (o:VisitOccurrence)-[:FOR_SUBJECT]->""" + S + """
                MATCH y = (o)-[:OCCURRENCE_OF]->(v)-[:IN_PROTOCOL_VERSION]->()
                OPTIONAL MATCH z = (t:TimingConstraint)-[:CONSTRAINS]->(v) OPTIONAL MATCH w = (t)-[:RELATIVE_TO]->()
                OPTIONAL MATCH a = (v)-[:FOR_ARM]->()
                RETURN x, y, z, w, a""", params, nodes, rels);
        db.readGraph("MATCH x = (d:ProtocolDeviation)-[:DEVIATION_OF]->" + S + " OPTIONAL MATCH y = (d)-[:RELATED_VISIT|RELATED_PLANNED_VISIT|DEVIATION_CATEGORY|DEVIATION_CLASS]->() RETURN x, y", params, nodes, rels);
        db.readGraph("MATCH x = (a:AdverseEvent)-[:EXPERIENCED_BY]->" + S + " OPTIONAL MATCH y = (r:SafetyReport)-[:REPORT_OF]->(a) OPTIONAL MATCH w = (r)-[:REPORT_RECIPIENT]->()"
                + " OPTIONAL MATCH z = (d:ProtocolDeviation)-[:RELATED_ADVERSE_EVENT]->(a) RETURN x, y, w, z", params, nodes, rels);

        List<Map<String, Object>> findings = new ArrayList<>();
        // 1. consent doesn't cover the protocol version in force
        for (var r : db.read("""
                MATCH """ + S + """
                -[:IN_STUDY]->(:Study)-[:HAS_PROTOCOL_VERSION]->(pv) WHERE pv.effectiveFrom IS NOT NULL
                  AND NOT EXISTS { MATCH (c:InformedConsent)-[:CONSENT_OF]->(s), (c)-[:CONSENTED_VERSION]->(cv) WHERE cv = pv OR EXISTS { MATCH (cv)-[:SUPERSEDES*1..]->(pv) } }
                MATCH (o:VisitOccurrence)-[f:FOR_SUBJECT]->(s) WHERE o.visitDate >= pv.effectiveFrom
                MATCH (o)-[oo:OCCURRENCE_OF]->(v)-[ip:IN_PROTOCOL_VERSION]->(vpv)
                OPTIONAL MATCH (c:InformedConsent)-[co:CONSENT_OF]->(s) OPTIONAL MATCH (c)-[cv:CONSENTED_VERSION]->(cpv)
                OPTIONAL MATCH (pv)-[sup:SUPERSEDES*1..]->(cpv)
                WITH s, pv, collect(DISTINCT o) AS os, collect(DISTINCT v) AS vs, collect(DISTINCT vpv) AS vpvs, collect(DISTINCT c) AS cs, collect(DISTINCT cpv) AS cpvs,
                     collect(DISTINCT f) + collect(DISTINCT oo) + collect(DISTINCT ip) + collect(DISTINCT co) + collect(DISTINCT cv) AS rs, collect(sup) AS sups
                RETURN pv.versionId AS ver, toString(pv.effectiveFrom) AS ef, size(os) AS n,
                       [x IN [s] + cs + cpvs + [pv] + vpvs + vs + os | elementId(x)] AS nodes,
                       [x IN rs | elementId(x)] + reduce(acc = [], l IN sups | acc + [r IN l | elementId(r)]) AS edges""", params)) {
            findings.add(Map.of("rule", "consent-outdated", "severity", "Warning",
                    "title", "No consent to protocol " + r.get("ver"),
                    "text", r.get("n") + " visits on or after " + r.get("ef") + " were collected under " + r.get("ver") + ", but the subject's consent only covers an earlier version.",
                    "nodes", uniq(r.get("nodes")), "edges", uniq(r.get("edges"))));
        }
        // 2. visits outside their window, measured from the anchor visit
        for (var r : db.read("""
                MATCH (o:VisitOccurrence)-[f:FOR_SUBJECT]->""" + S + """
                , (o)-[oo:OCCURRENCE_OF]->(v)<-[ct:CONSTRAINS]-(t:TimingConstraint)-[rt:RELATIVE_TO]->(a)
                WHERE a.isAnchor = true AND (o.studyDay < t.earliestOffsetDays OR o.studyDay > t.latestOffsetDays)
                OPTIONAL MATCH (ao:VisitOccurrence)-[af:FOR_SUBJECT]->(s) WHERE (ao)-[:OCCURRENCE_OF]->(a)
                OPTIONAL MATCH (ao)-[aoo:OCCURRENCE_OF]->(a)
                OPTIONAL MATCH (d:ProtocolDeviation)-[dr:RELATED_VISIT]->(o)
                RETURN v.oid AS visit, o.studyDay AS day, t.earliestOffsetDays AS e, t.latestOffsetDays AS l, d IS NOT NULL AS reported,
                       [x IN [s, o, v, t, a, ao, d] WHERE x IS NOT NULL | elementId(x)] AS nodes,
                       [x IN [f, oo, ct, rt, af, aoo, dr] WHERE x IS NOT NULL | elementId(x)] AS edges""", params)) {
            boolean rep = Boolean.TRUE.equals(r.get("reported"));
            findings.add(Map.of("rule", rep ? "visit-out-of-window" : "out-of-window-not-reported", "severity", rep ? "Warning" : "Violation",
                    "title", r.get("visit") + " out of window" + (rep ? " (deviation recorded)" : ", no deviation"),
                    "text", r.get("visit") + " happened on study day " + r.get("day") + "; the protocol window is days " + r.get("e") + " to " + r.get("l") + " from the anchor visit (day 0).",
                    "nodes", uniq(r.get("nodes")), "edges", uniq(r.get("edges"))));
        }
        // 3. visits whose window closed with no visit and no missed-visit deviation (same logic as visits_due)
        for (var d : tools.due(String.valueOf(sid), null, String.valueOf(k), 0)) {
            if (!"overdue".equals(d.get("status")) || Boolean.TRUE.equals(d.get("missedVisitReported"))) continue;
            Map<String, Map<String, Object>> extraN = new LinkedHashMap<>(), extraR = new LinkedHashMap<>();
            var fp = p("sid", sid, "k", k, "oid", d.get("visit"));
            String q = """
                    MATCH (c:InformedConsent)-[co:CONSENT_OF]->""" + S + """
                    , (c)-[cv:CONSENTED_VERSION]->(pv)
                    WHERE NOT EXISTS { MATCH (c2:InformedConsent)-[:CONSENT_OF]->(s), (c2)-[:CONSENTED_VERSION]->(pv2)-[:SUPERSEDES*1..]->(pv) }
                    MATCH x = (v:PlannedVisit {oid: $oid})-[:IN_PROTOCOL_VERSION]->(pv)
                    MATCH y = (t:TimingConstraint)-[:CONSTRAINS]->(v), z = (t)-[:RELATIVE_TO]->(a)
                    OPTIONAL MATCH w = (ao:VisitOccurrence)-[:OCCURRENCE_OF]->(a) WHERE (ao)-[:FOR_SUBJECT]->(s)
                    OPTIONAL MATCH u = (ao)-[:FOR_SUBJECT]->(s)
                    RETURN s, c, co, cv, x, y, z, w, u""";
            db.readGraph(q, fp, extraN, extraR);
            extraN.forEach((id, n) -> { Map<String, Object> m = new LinkedHashMap<>(n); if (!nodes.containsKey(id)) m.put("missing", true); nodes.putIfAbsent(id, m); });
            extraR.forEach((id, r) -> { Map<String, Object> m = new LinkedHashMap<>(r); if (!rels.containsKey(id)) m.put("missing", true); rels.putIfAbsent(id, m); });
            findings.add(Map.of("rule", "missed-visit-not-reported", "severity", "Warning",
                    "title", d.get("visit") + " missed, no deviation",
                    "text", d.get("visit") + "'s window closed on " + d.get("windowCloses") + " (opened " + d.get("windowOpens") + "). There is no visit for it and no missed-visit deviation.",
                    "nodes", new ArrayList<>(extraN.keySet()), "edges", new ArrayList<>(extraR.keySet())));
        }
        // 4. a visit that belongs to another arm
        for (var r : db.read("""
                MATCH (o:VisitOccurrence)-[f:FOR_SUBJECT]->""" + S + """
                -[sa:ASSIGNED_ARM]->(arm), (o)-[oo:OCCURRENCE_OF]->(v)-[fa:FOR_ARM]->(other)
                WHERE NOT (v)-[:FOR_ARM]->(arm)
                RETURN v.oid AS visit, other.name AS other, arm.name AS arm,
                       [x IN [s, o, v, other, arm] | elementId(x)] AS nodes, [x IN [f, oo, fa, sa] | elementId(x)] AS edges""", params)) {
            findings.add(Map.of("rule", "visit-wrong-arm", "severity", "Violation", "title", r.get("visit") + " is for another arm",
                    "text", r.get("visit") + " is only for " + r.get("other") + ", but the subject is on " + r.get("arm") + ".",
                    "nodes", uniq(r.get("nodes")), "edges", uniq(r.get("edges"))));
        }

        // 5. serious events the sponsor heard about late or not at all
        for (var r : db.read("""
                MATCH (a:AdverseEvent {serious: true})-[eb:EXPERIENCED_BY]->""" + S + """

                WHERE a.awareOn IS NOT NULL
                OPTIONAL MATCH (rp:SafetyReport)-[ro:REPORT_OF]->(a) WHERE EXISTS { MATCH (rp)-[:REPORT_RECIPIENT]->(:ReportRecipient {code: 'RECIPIENT_SPONSOR'}) }
                WITH s, a, eb, rp, ro ORDER BY rp.submittedOn
                WITH s, a, eb, collect(rp)[0] AS rp, collect(ro)[0] AS ro
                WHERE coalesce(rp.submittedOn, $asOf) > a.awareOn + duration({days: 1})
                OPTIONAL MATCH (d:ProtocolDeviation)-[rd:RELATED_ADVERSE_EVENT]->(a) WHERE EXISTS { MATCH (d)-[:DEVIATION_CATEGORY]->(:DeviationCategory {code: 'DEV_SAFETY_REPORTING'}) }
                RETURN a.preferredTerm AS term, toString(a.awareOn) AS aware, toString(rp.submittedOn) AS told, d IS NOT NULL AS reported,
                       [x IN [s, a, rp, d] WHERE x IS NOT NULL | elementId(x)] AS nodes, [x IN [eb, ro, rd] WHERE x IS NOT NULL | elementId(x)] AS edges""", params)) {
            boolean told = r.get("told") != null, rep = Boolean.TRUE.equals(r.get("reported"));
            findings.add(Map.of("rule", !told ? "sae-not-reported" : rep ? "sae-reported-late" : "sae-late-no-deviation", "severity", "Violation",
                    "title", "Serious event " + r.get("term") + (told ? " reported late" + (rep ? " (deviation recorded)" : ", no deviation") : " not reported"),
                    "text", "The site became aware on " + r.get("aware") + "; " + (told ? "the sponsor was first told on " + r.get("told") + "." : "there is no report to the sponsor."),
                    "nodes", uniq(r.get("nodes")), "edges", uniq(r.get("edges"))));
        }

        // captions for the page
        List<Map<String, Object>> outNodes = new ArrayList<>();
        for (var n : nodes.values()) {
            @SuppressWarnings("unchecked") List<String> labels = (List<String>) n.get("labels");
            @SuppressWarnings("unchecked") Map<String, Object> pr = (Map<String, Object>) n.get("props");
            String type = labels.contains("Reference") ? labels.stream().filter(l -> !l.equals("Reference")).findFirst().orElse("Reference")
                    : labels.stream().filter(l -> !List.of("Organization").contains(l)).findFirst().orElse(labels.get(0));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", n.get("id"));
            m.put("type", type);
            m.put("label", caption(type, pr));
            m.put("missing", n.getOrDefault("missing", false));
            m.put("props", pr);
            outNodes.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("as_of", asOf.toString());
        out.put("subject", sid + "|" + k);
        out.put("root", nodes.keySet().stream().filter(id -> outNodes.stream().anyMatch(x -> x.get("id").equals(id) && "StudySubject".equals(x.get("type")))).findFirst().orElse(null));
        out.put("nodes", outNodes);
        out.put("edges", new ArrayList<>(rels.values()));
        out.put("findings", findings);
        return out;
    }

    private static List<Object> uniq(Object list) {
        return new ArrayList<>(new LinkedHashSet<>((Collection<?>) list));
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private static String caption(String type, Map<String, Object> p) {
        String key = str(p.get("key"));
        String[] kp = key.split("\\|");
        return switch (type) {
            case "StudySubject" -> "Subject " + str(p.get("subjectKey"));
            case "Site" -> "Site " + str(p.get("siteId"));
            case "Arm" -> "Arm: " + str(p.get("name"));
            case "Study" -> str(p.get("studyId"));
            case "InformedConsent" -> "Consent signed " + str(p.get("signedOn"));
            case "ProtocolVersion" -> "Protocol " + str(p.get("versionId")) + (p.get("effectiveFrom") != null ? " (from " + p.get("effectiveFrom") + ")" : "");
            case "VisitOccurrence" -> (kp.length > 3 ? kp[3] : "visit") + (kp.length > 4 && !"1".equals(kp[4]) ? " #" + kp[4] : "")
                    + " · " + str(p.get("visitDate")) + (p.get("studyDay") != null ? " · day " + p.get("studyDay") : "");
            case "PlannedVisit" -> "Planned " + str(p.get("oid")) + (Boolean.TRUE.equals(p.get("isAnchor")) ? " (day 0)" : "") + (kp.length > 2 ? " · " + kp[2] : "");
            case "TimingConstraint" -> "Window " + str(p.get("earliestOffsetDays")) + ".." + str(p.get("latestOffsetDays")) + " (target " + str(p.get("targetOffsetDays")) + ")";
            case "AdverseEvent" -> (Boolean.TRUE.equals(p.get("serious")) ? "SAE: " : "AE: ") + str(p.get("preferredTerm")) + " · " + str(p.get("startedOn"));
            case "SafetyReport" -> "Report " + str(p.get("submittedOn"));
            case "ProtocolDeviation" -> "Deviation " + str(p.get("reportedOn"));
            default -> str(p.getOrDefault("code", p.getOrDefault("name", type)));
        };
    }
}
