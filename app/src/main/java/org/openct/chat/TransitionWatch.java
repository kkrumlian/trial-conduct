package org.openct.chat;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.openct.chat.Views.*;

/**
 * Transition Watch (Amendment What-If, F10): once an amendment is loaded as a real protocol version, how far the study
 * has moved onto it. Read from the live graph, as of the study's evaluation date:
 * <ul>
 *   <li>active subjects not yet re-consented to the version in effect (the what-if's {@code reconsent} query, run on
 *       the real version), with their next visit;</li>
 *   <li>visits held on or after the version's effective date but recorded against an older version;</li>
 *   <li>sites, with the share of their active subjects re-consented; a site is lagging when it is below the study's
 *       share or has visits under an older version.</li>
 * </ul>
 * Nothing here unblinds: no arms, doses or kits.
 */
final class TransitionWatch {
    private TransitionWatch() { }

    /** How far below the study's re-consent share a site may be before it counts as lagging (5 points). */
    static final double LAG = 0.05;

    static final String OLD_VISITS = """
            MATCH (cur:ProtocolVersion {key: $version})-[:SUPERSEDES*1..]->(pv:ProtocolVersion)
            MATCH (v:PlannedVisit)-[:IN_PROTOCOL_VERSION]->(pv), (o:VisitOccurrence)-[:OCCURRENCE_OF]->(v), (o)-[:FOR_SUBJECT]->(s:StudySubject)
            MATCH (s)-[:IN_STUDY]->(:Study {studyId: $study})
            WHERE o.visitDate >= $effective AND o.visitDate <= $asOf
            OPTIONAL MATCH (s)-[:ENROLLED_AT]->(site:Site)
            RETURN s.studyId + '|' + s.subjectKey AS subject, site.siteId AS site, v.oid AS visit, v.name AS name,
                   toString(o.visitDate) AS date, pv.versionId AS version
            ORDER BY date DESC, subject""";

    static final String ACTIVE = """
            MATCH (s:StudySubject)-[:IN_STUDY]->(:Study {studyId: $study}), (s)-[:SUBJECT_STATUS]->(ss:SubjectStatus)
            WHERE ss.code IN ['ENROLLED', 'SCREENING']
            OPTIONAL MATCH (s)-[:ENROLLED_AT]->(site:Site)
            RETURN site.siteId AS site, count(s) AS active ORDER BY site""";

    static Panel panel(Tenant t, Access.Principal who, Map<String, Object> a) {
        String sid = t.studyFor(a);
        if (sid == null) return WhatIfViews.missing("Which study?");
        LocalDate asOf = t.asOf(sid);
        // the version in effect: the latest effective date on or before the as-of date
        var vs = t.db.read("""
                MATCH (:Study {studyId: $s})-[:HAS_PROTOCOL_VERSION]->(pv:ProtocolVersion)
                OPTIONAL MATCH (pv)-[:SUPERSEDES]->(old:ProtocolVersion)
                RETURN pv.key AS key, pv.versionId AS version, toString(pv.effectiveFrom) AS eff, old.key AS base, old.versionId AS baseVersion
                ORDER BY eff DESC""", Map.of("s", sid));
        Map<String, Object> cur = null;
        for (var v : vs)
            if (v.get("eff") != null && !LocalDate.parse(String.valueOf(v.get("eff")).substring(0, 10)).isAfter(asOf)) { cur = v; break; }
        if (cur == null || cur.get("base") == null)
            return WhatIfViews.missing("No transition to watch: " + sid + " has one protocol version in effect.");
        LocalDate eff = LocalDate.parse(String.valueOf(cur.get("eff")).substring(0, 10));
        String ver = String.valueOf(cur.get("version"));
        Map<String, Object> p = new HashMap<>(Map.of("study", sid, "version", cur.get("key"), "base", cur.get("base"), "asOf", asOf, "effective", eff));
        var reconsent = t.db.read(WhatIf.impactQueries().get("reconsent"), p);
        var oldVisits = t.db.read(OLD_VISITS, p);
        var active = t.db.read(ACTIVE, Map.of("study", sid));

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, long[]> sites = new TreeMap<>();   // site -> {active, not re-consented, old-version visits}
        for (var x : active) sites.computeIfAbsent(site(x.get("site")), k -> new long[3])[0] = ((Number) x.get("active")).longValue();
        for (var c : reconsent) {
            sites.computeIfAbsent(site(c.get("site")), k -> new long[3])[1]++;
            Map<String, Object> x = row("Not re-consented", c.get("site"), c.get("subject"), "Consent to " + ver);
            Object consented = c.get("consented");
            x.put("detail", pretty(String.valueOf(c.get("status"))) + "; consented to "
                    + (consented instanceof List<?> l && !l.isEmpty() ? String.join(", ", l.stream().map(String::valueOf).toList()) : "nothing on record")
                    + "; " + (c.get("nextVisit") == null ? "no scheduled visit left" : "next visit " + c.get("nextVisit")));
            x.put("daysToNext", c.get("daysToNext"));
            rows.add(x);
        }
        for (var o : oldVisits) {
            sites.computeIfAbsent(site(o.get("site")), k -> new long[3])[2]++;
            Map<String, Object> x = row("Visit under old version", o.get("site"), o.get("subject"), o.get("visit") + " · " + o.get("name"));
            x.put("detail", "held " + o.get("date") + " under " + o.get("version") + ", after " + ver + " took effect on " + eff);
            rows.add(x);
        }
        long totalActive = sites.values().stream().mapToLong(v -> v[0]).sum(), totalOpen = reconsent.size();
        double studyShare = totalActive == 0 ? 1 : (double) (totalActive - totalOpen) / totalActive;
        long lagging = 0;
        for (var e : sites.entrySet()) {
            long[] v = e.getValue();
            double share = v[0] == 0 ? 1 : (double) (v[0] - v[1]) / v[0];
            boolean lag = (v[1] > 0 && share < studyShare - LAG) || v[2] > 0;
            if (lag) lagging++;
            Map<String, Object> x = row(lag ? "Lagging site" : "Site", "no site".equals(e.getKey()) ? null : e.getKey(), null,
                    (v[0] - v[1]) + " of " + v[0] + " active subjects re-consented (" + Math.round(share * 100) + "%)");
            x.put("detail", (v[2] == 0 ? "no visits under an older version" : v[2] + " visit" + (v[2] == 1 ? "" : "s") + " under an older version")
                    + "; study: " + Math.round(studyShare * 100) + "%");
            x.put("outstanding", v[1]);
            rows.add(x);
        }
        long days = ChronoUnit.DAYS.between(eff, asOf);
        Builder b = new Builder(newSurfaceId("transition_watch"));
        b.data.set("rows", App.M.valueToTree(rows));
        b.data.put("study", sid);
        String metrics = b.row("metrics", List.of(
                b.metric("m_consent", "Not re-consented", totalOpen, "active subjects, to " + ver, totalOpen > 0 ? "warn" : "ok", eq("kind", "Not re-consented")),
                b.metric("m_old", "Visits under old version", oldVisits.size(), "since " + eff, oldVisits.isEmpty() ? "ok" : "err", eq("kind", "Visit under old version")),
                b.metric("m_sites", "Lagging sites", lagging, "of " + sites.size() + " sites", lagging > 0 ? "warn" : "ok", eq("kind", "Lagging site")),
                b.metric("m_days", "Days in effect", days, ver + " since " + eff, "neutral"),
                b.metric("m_all", "All", rows.size(), "every row", "neutral", all())));
        b.table("table", null, List.of(col("kind", "Kind", "text"), col("site", "Site", "text"), col("subject", "Subject", "subject"),
                col("what", "What", "text"), col("detail", "Detail", "long"), col("daysToNext", "Days to next visit", "number")),
                "open_subject", List.of("subject"),
                "Click a subject to open their timeline. A site is lagging when its share re-consented is more than 5 points below the study's, or it has visits under an older version.");
        b.basic("sub", "Text").put("variant", "caption").put("text", ver + " (" + cur.get("version") + " supersedes " + cur.get("baseVersion")
                + ") took effect " + eff + " · " + (totalActive - totalOpen) + " of " + totalActive + " active subjects re-consented (" + Math.round(studyShare * 100) + "%) · data as of " + asOf);
        b.root(b.heading("Transition Watch · " + sid + " " + ver), "sub", metrics, "table");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("study", sid);
        result.put("version", ver);
        result.put("effectiveFrom", eff.toString());
        result.put("asOf", asOf.toString());
        result.put("notReconsented", totalOpen);
        result.put("activeSubjects", totalActive);
        result.put("visitsUnderOldVersion", oldVisits.size());
        result.put("laggingSites", rows.stream().filter(x -> "Lagging site".equals(x.get("kind"))).map(x -> String.valueOf(x.get("site"))).toList());
        result.put("subjects", reconsent.stream().limit(30).map(c -> Map.of("subject", String.valueOf(c.get("subject")), "site", String.valueOf(c.get("site")))).toList());
        return new Panel(result, b.messages(), "Transition Watch " + ver + " " + sid, "transition_watch", Map.of("study", sid));
    }

    private static String site(Object s) { return s == null ? "no site" : String.valueOf(s); }

    private static Map<String, Object> row(String kind, Object site, Object subject, Object what) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("kind", kind);
        x.put("site", site);
        x.put("subject", subject);
        x.put("what", what);
        x.put("detail", null);
        x.put("daysToNext", null);
        return x;
    }
}
