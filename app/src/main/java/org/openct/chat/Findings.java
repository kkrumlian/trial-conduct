package org.openct.chat;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The findings store: every rule result kept as a {@code Finding} node, so a problem has a history (first and last
 * seen, opened, resolved) instead of being recomputed and forgotten on each question.
 * <p>
 * A finding's key is its rule plus its focus (the record the rule is about), so the same problem found on the next run
 * is the same node. Each run re-evaluates every rule per study, as of that study's date ({@link Tenant#asOf}), and diffs
 * the result against the stored findings: a new key opens a finding, a stored one that is no longer found is resolved,
 * a resolved one found again is reopened, and the rest get a new lastSeenOn. Status is open, actioned, resolved or
 * dismissed; actioned and dismissed are for the actions that come later (raise a query, flag a deviation, dismiss), and
 * a run leaves them as they are while the problem is still there.
 * <p>
 * Edges: {@code ABOUT} to the focus record and {@code EVIDENCE} to the other records the rule matched (its evidence
 * keys). Each run also writes one {@code FindingRun} per study with its counts. Both labels are the app's own records:
 * bundle loads never touch them and a rebuild keeps them (the next run links them again to the reloaded records).
 * Issues (the hand-off of a finding to the EDC) will hang off a finding with their own edge; nothing here assumes there
 * are none.
 * <p>
 * Runs happen when a tenant starts, after a study is loaded or the database rebuilt, every day just after midnight
 * (CT_TIMEZONE), and when an admin asks (POST /api/findings/refresh). The read-only run_rule_checks tool stays as it was.
 */
final class Findings {
    private Findings() { }

    /** A Cypher predicate on {@code n}: records that are study data (a rebuild wipes these, never the app's own). */
    static final String NOT_APP_OWNED = "NOT n:Finding AND NOT n:FindingRun";

    static final List<String> STATUSES = List.of("open", "actioned", "resolved", "dismissed");

    /** Key prefix -> node label, from the ontology's key patterns (core/cypher/graph-model.yaml). */
    static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("ACCT", "AccountabilityRecord"), Map.entry("AE", "AdverseEvent"), Map.entry("ARM", "Arm"),
            Map.entry("AU", "AuditRecord"), Map.entry("CL", "CodeList"), Map.entry("CLI", "CodeListItem"),
            Map.entry("Q", "DataQuery"), Map.entry("DOSE", "DoseAdministration"), Map.entry("REG", "DosingRegimen"),
            Map.entry("KIT", "DrugKit"), Map.entry("CRIT", "EligibilityCriterion"), Map.entry("EP", "Epoch"),
            Map.entry("FORM", "FormDefinition"), Map.entry("FI", "FormInstance"), Map.entry("IC", "InformedConsent"),
            Map.entry("IP", "InvestigationalProduct"), Map.entry("ITEM", "ItemDefinition"), Map.entry("IG", "ItemGroupDefinition"),
            Map.entry("IR", "ItemRef"), Map.entry("IV", "ItemValue"), Map.entry("MU", "MeasurementUnit"), Map.entry("OBJ", "Objective"),
            Map.entry("ACT", "PlannedActivity"), Map.entry("VIS", "PlannedVisit"), Map.entry("DEV", "ProtocolDeviation"),
            Map.entry("PV", "ProtocolVersion"), Map.entry("SR", "SafetyReport"), Map.entry("SA", "ScheduledActivity"),
            Map.entry("STUDY", "Study"), Map.entry("SUBJ", "StudySubject"), Map.entry("TC", "TimingConstraint"),
            Map.entry("VO", "VisitOccurrence"));

    // ------------------------------------------------------------------ keys
    /** The study a rule result belongs to: the first study ID found among the segments of its focus, then of its evidence keys. */
    static String studyOf(String focus, List<String> evidence, Collection<String> studies) {
        List<String> keys = new ArrayList<>();
        if (focus != null) keys.add(focus);
        if (evidence != null) keys.addAll(evidence);
        for (String k : keys) {
            String[] seg = k.split("\\|");
            if (seg.length > 1 && studies.contains(seg[1])) return seg[1];   // PREFIX|study|...
            if (studies.contains(seg[0])) return seg[0];                     // study|subject (subject-level rules)
            for (String s : seg) if (studies.contains(s)) return s;            // AU|IV|study|...
        }
        return null;
    }

    /** The label and key of the record a key names, or null when it isn't a keyed record. Subject focus is study|subject. */
    static String[] ref(String key, Collection<String> studies) {
        if (key == null) return null;
        int i = key.indexOf('|');
        if (i < 0) return null;
        String pre = key.substring(0, i);
        if (LABELS.containsKey(pre)) return new String[]{LABELS.get(pre), key};
        if (studies.contains(pre)) return new String[]{"StudySubject", "SUBJ|" + key};
        return null;
    }

    /** The subject a finding concerns, as study|subject, when its focus or evidence names one. */
    static String subjectOf(String focus, List<String> evidence, Collection<String> studies) {
        if (evidence != null) for (String e : evidence) if (e.startsWith("SUBJ|")) return e.substring(5);
        if (focus == null) return null;
        String[] seg = focus.split("\\|");
        if (seg.length == 2 && studies.contains(seg[0])) return focus;
        int at = seg.length > 0 && seg[0].equals("AU") ? 2 : 1;   // AU|IV|study|subject|...
        if (seg.length > at + 1 && studies.contains(seg[at]) && Set.of("VO", "AE", "DOSE", "FI", "IV", "IC").contains(seg[at - 1]))
            return seg[at] + "|" + seg[at + 1];
        return null;
    }

    // ------------------------------------------------------------------ runs
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    private static final Set<String> SCHEMA_DONE = ConcurrentHashMap.newKeySet();

    static void ensureSchema(Tenant t) {
        if (!SCHEMA_DONE.add(t.id)) return;
        t.db.write("CREATE CONSTRAINT finding_key IF NOT EXISTS FOR (n:Finding) REQUIRE n.key IS UNIQUE", Map.of());
        t.db.write("CREATE CONSTRAINT finding_run_key IF NOT EXISTS FOR (n:FindingRun) REQUIRE n.key IS UNIQUE", Map.of());
    }

    static void refreshQuietly(Tenant t, String trigger) {
        try {
            refresh(t, trigger);
        } catch (Exception e) {
            App.log("tenant " + t.id + ": findings run (" + trigger + ") failed: " + e);
        }
    }

    /** One problem as this run sees it: all rows of one rule about one focus record. */
    private static final class Current {
        String rule, focus, study, severity;
        final TreeSet<String> details = new TreeSet<>();
        final LinkedHashSet<String> evidence = new LinkedHashSet<>();
    }

    /** Runs every rule for every study in the tenant and diffs the results with the stored findings. Returns counts per study. */
    static Map<String, Object> refresh(Tenant t, String trigger) {
        if (t.db == null || t.tools == null) return Map.of();
        synchronized (LOCKS.computeIfAbsent(t.id, k -> new Object())) {
            ensureSchema(t);
            List<String> studies = t.studyIds();
            Map<LocalDate, List<String>> byDate = new TreeMap<>();
            for (String s : studies) byDate.computeIfAbsent(t.asOf(s), d -> new ArrayList<>()).add(s);
            String ranAt = Instant.now().toString();
            Map<String, Object> out = new LinkedHashMap<>();
            for (var g : byDate.entrySet()) {
                LocalDate date = g.getKey();
                List<String> sids = g.getValue();
                Map<String, Current> current = new LinkedHashMap<>();
                List<Tools.Hit> hits = t.tools.at(date).ruleHits(null);
                for (Tools.Hit h : hits) {
                    if (h.focus() == null) continue;
                    String sid = studyOf(h.focus(), h.evidence(), studies);
                    if (sid == null || !sids.contains(sid)) continue;
                    String key = "FINDING|" + h.rule() + "|" + h.focus();
                    Current c = current.computeIfAbsent(key, k -> new Current());
                    c.rule = h.rule();
                    c.focus = h.focus();
                    c.study = sid;
                    c.severity = h.severity();
                    if (h.detail() != null) c.details.add(h.detail());
                    c.evidence.addAll(h.evidence());
                }
                Map<String, Map<String, Object>> stored = new HashMap<>();
                for (var r : t.db.read("MATCH (f:Finding) WHERE f.study IN $s RETURN f.key AS key, f.status AS status, f.firstSeenOn AS firstSeenOn, f.openedAt AS openedAt, f.reopened AS reopened",
                        Map.of("s", sids)))
                    stored.put(String.valueOf(r.get("key")), r);
                Map<String, int[]> counts = new LinkedHashMap<>();   // per study: opened, reopened, resolved
                for (String s : sids) counts.put(s, new int[3]);
                List<Map<String, Object>> upserts = new ArrayList<>();
                for (var e : current.entrySet()) {
                    Current c = e.getValue();
                    Map<String, Object> old = stored.get(e.getKey());
                    String status;
                    Object firstSeen, openedAt;
                    long reopened = old == null || old.get("reopened") == null ? 0 : ((Number) old.get("reopened")).longValue();
                    if (old == null) {
                        status = "open"; firstSeen = date; openedAt = ranAt;
                        counts.get(c.study)[0]++;
                    } else if ("resolved".equals(old.get("status"))) {
                        status = "open"; firstSeen = LocalDate.parse(String.valueOf(old.get("firstSeenOn"))); openedAt = ranAt; reopened++;
                        counts.get(c.study)[1]++;
                    } else {
                        status = String.valueOf(old.get("status")); firstSeen = LocalDate.parse(String.valueOf(old.get("firstSeenOn")));
                        openedAt = old.get("openedAt");
                    }
                    Map<String, Object> row = new HashMap<>();
                    row.put("key", e.getKey());
                    row.put("rule", c.rule);
                    row.put("focus", c.focus);
                    row.put("study", c.study);
                    row.put("severity", c.severity);
                    row.put("detail", String.join("; ", c.details));
                    row.put("evidence", new ArrayList<>(c.evidence));
                    row.put("subject", subjectOf(c.focus, new ArrayList<>(c.evidence), studies));
                    row.put("status", status);
                    row.put("firstSeenOn", firstSeen);
                    row.put("openedAt", openedAt);
                    row.put("reopened", reopened);
                    upserts.add(row);
                }
                // stored findings this run no longer sees are resolved
                List<String> gone = new ArrayList<>();
                for (var e : stored.entrySet())
                    if (!current.containsKey(e.getKey()) && !"resolved".equals(e.getValue().get("status"))) gone.add(e.getKey());
                if (!gone.isEmpty())
                    for (var r : t.db.read("MATCH (f:Finding) WHERE f.key IN $k RETURN f.study AS study, count(*) AS n", Map.of("k", gone)))
                        counts.computeIfAbsent(String.valueOf(r.get("study")), x -> new int[3])[2] += ((Number) r.get("n")).intValue();
                write(t, upserts, gone, date, ranAt, studies);
                for (String s : sids) {
                    int[] n = counts.get(s);
                    Map<String, Object> run = new LinkedHashMap<>();
                    run.put("study", s);
                    run.put("asOf", date.toString());
                    run.put("ranAt", ranAt);
                    run.put("trigger", trigger);
                    run.put("opened", n[0]);
                    run.put("reopened", n[1]);
                    run.put("resolved", n[2]);
                    var st = t.db.read("MATCH (f:Finding {study: $s}) RETURN f.status AS status, count(*) AS n", Map.of("s", s));
                    Map<String, Long> byStatus = new LinkedHashMap<>();
                    for (String x : STATUSES) byStatus.put(x, 0L);
                    for (var r : st) byStatus.put(String.valueOf(r.get("status")), ((Number) r.get("n")).longValue());
                    run.put("open", byStatus.get("open"));
                    run.put("actioned", byStatus.get("actioned"));
                    run.put("dismissed", byStatus.get("dismissed"));
                    Map<String, Object> p = new HashMap<>(run);
                    p.put("key", "RUN|" + s + "|" + ranAt);
                    p.put("asOf", date);
                    t.db.write("""
                            MERGE (r:FindingRun {key: $key})
                            SET r.study = $study, r.asOf = $asOf, r.ranAt = $ranAt, r.trigger = $trigger, r.opened = $opened,
                                r.reopened = $reopened, r.resolved = $resolved, r.open = $open, r.actioned = $actioned, r.dismissed = $dismissed""", p);
                    out.put(s, run);
                }
            }
            if (!out.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                out.forEach((s, r) -> {
                    @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) r;
                    sb.append(" ").append(s).append(" as of ").append(m.get("asOf")).append(": ").append(m.get("opened")).append(" new, ")
                            .append(m.get("reopened")).append(" reopened, ").append(m.get("resolved")).append(" resolved, ").append(m.get("open")).append(" open;");
                });
                App.log("tenant " + t.id + ": findings run (" + trigger + ")" + sb);
            }
            return out;
        }
    }

    private static void write(Tenant t, List<Map<String, Object>> upserts, List<String> gone, LocalDate date, String ranAt, List<String> studies) {
        for (int i = 0; i < upserts.size(); i += 500) {
            List<Map<String, Object>> batch = upserts.subList(i, Math.min(upserts.size(), i + 500));
            t.db.write("""
                    UNWIND $rows AS r
                    MERGE (f:Finding {key: r.key})
                    SET f.rule = r.rule, f.focus = r.focus, f.study = r.study, f.severity = r.severity, f.detail = r.detail,
                        f.evidence = r.evidence, f.subject = r.subject, f.status = r.status, f.firstSeenOn = r.firstSeenOn,
                        f.lastSeenOn = $date, f.lastSeenAt = $ranAt, f.openedAt = r.openedAt, f.reopened = r.reopened, f.resolvedOn = null, f.resolvedAt = null""",
                    Map.of("rows", batch, "date", date, "ranAt", ranAt));
            // links: drop the old ones and link the records found this time (a rebuild replaced them, or the evidence changed)
            List<String> keys = batch.stream().map(r -> String.valueOf(r.get("key"))).toList();
            t.db.write("UNWIND $k AS k MATCH (f:Finding {key: k})-[e:ABOUT|EVIDENCE]->() DELETE e", Map.of("k", keys));
            Map<String, List<Map<String, Object>>> about = new TreeMap<>(), evidence = new TreeMap<>();
            for (var r : batch) {
                String[] f = ref(String.valueOf(r.get("focus")), studies);
                if (f != null) about.computeIfAbsent(f[0], x -> new ArrayList<>()).add(Map.of("f", r.get("key"), "n", f[1]));
                @SuppressWarnings("unchecked") List<String> ev = (List<String>) r.get("evidence");
                for (String k : ev) {
                    String[] e = ref(k, studies);
                    if (e != null) evidence.computeIfAbsent(e[0], x -> new ArrayList<>()).add(Map.of("f", r.get("key"), "n", e[1]));
                }
            }
            // labels come from the fixed LABELS map, never from data, so they are safe to put in the query
            about.forEach((label, rows) -> t.db.write("UNWIND $rows AS r MATCH (f:Finding {key: r.f}) MATCH (n:" + label + " {key: r.n}) MERGE (f)-[:ABOUT]->(n)", Map.of("rows", rows)));
            evidence.forEach((label, rows) -> t.db.write("UNWIND $rows AS r MATCH (f:Finding {key: r.f}) MATCH (n:" + label + " {key: r.n}) MERGE (f)-[:EVIDENCE]->(n)", Map.of("rows", rows)));
        }
        if (!gone.isEmpty())
            t.db.write("UNWIND $k AS k MATCH (f:Finding {key: k}) SET f.status = 'resolved', f.resolvedOn = $date, f.resolvedAt = $ranAt",
                    Map.of("k", gone, "date", date, "ranAt", ranAt));
    }

    /** Drops the findings and runs of studies taken out of the tenant. */
    static void forget(Tenant t, Collection<String> studies) {
        if (studies.isEmpty()) return;
        try {
            ensureSchema(t);
            t.db.write("MATCH (f:Finding) WHERE f.study IN $s DETACH DELETE f", Map.of("s", new ArrayList<>(studies)));
            t.db.write("MATCH (r:FindingRun) WHERE r.study IN $s DETACH DELETE r", Map.of("s", new ArrayList<>(studies)));
        } catch (Exception e) {
            App.log("tenant " + t.id + ": can't delete the findings of " + studies + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ reading
    /** The latest run for a study, or null. */
    static Map<String, Object> lastRun(Tenant t, String study) {
        ensureSchema(t);
        var r = t.db.read("""
                MATCH (r:FindingRun {study: $s}) RETURN r.ranAt AS ranAt, r.asOf AS asOf, r.trigger AS trigger, r.opened AS opened,
                       r.reopened AS reopened, r.resolved AS resolved, r.open AS open, r.actioned AS actioned, r.dismissed AS dismissed
                ORDER BY ranAt DESC LIMIT 1""", Map.of("s", study));
        return r.isEmpty() ? null : r.get(0);
    }

    /** A study's findings for {@code who}: every status, newest first; blinded users don't see the detail of unblinding rules. */
    static Map<String, Object> list(Tenant t, String study, Access.Principal who) {
        ensureSchema(t);
        Map<String, Object> run = lastRun(t, study);
        String ranAt = run == null ? "" : String.valueOf(run.get("ranAt"));
        Map<String, String> titles = Tools.ruleTitles();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var r : t.db.read("""
                MATCH (f:Finding {study: $s})
                RETURN f.key AS key, f.rule AS rule, f.severity AS severity, f.status AS status, f.focus AS focus, f.detail AS detail,
                       f.subject AS subject, f.evidence AS evidence, f.firstSeenOn AS firstSeenOn, f.lastSeenOn AS lastSeenOn,
                       f.resolvedOn AS resolvedOn, f.openedAt AS openedAt, f.resolvedAt AS resolvedAt, f.reopened AS reopened
                ORDER BY f.lastSeenOn DESC, f.rule, f.focus""", Map.of("s", study))) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            String rule = String.valueOf(r.get("rule"));
            m.put("title", titles.getOrDefault(rule, rule));
            m.put("new", "open".equals(r.get("status")) && ranAt.equals(r.get("openedAt")));
            m.put("justResolved", "resolved".equals(r.get("status")) && ranAt.equals(r.get("resolvedAt")));
            Object first = r.get("firstSeenOn"), end = "resolved".equals(r.get("status")) ? r.get("resolvedOn") : r.get("lastSeenOn");
            try { m.put("daysOpen", Math.max(0, Duration.between(LocalDate.parse(String.valueOf(first)).atStartOfDay(), LocalDate.parse(String.valueOf(end)).atStartOfDay()).toDays())); }
            catch (Exception e) { m.put("daysOpen", null); }
            if (r.get("evidence") instanceof List<?> ev) m.put("evidence", String.join(", ", ev.stream().map(String::valueOf).toList()));
            if (!who.unblinded() && Access.UNBLINDING_RULES.contains(rule)) {
                m.put("detail", Access.HIDDEN);
                m.put("evidence", Access.HIDDEN);
            }
            m.remove("openedAt");
            m.remove("resolvedAt");
            rows.add(m);
        }
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String s : STATUSES) byStatus.put(s, 0L);
        for (var m : rows) byStatus.merge(String.valueOf(m.get("status")), 1L, Long::sum);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("study", study);
        out.put("as_of", t.asOf(study).toString());
        out.put("lastRun", run);
        out.put("byStatus", byStatus);
        out.put("findings", rows);
        return out;
    }

    // ------------------------------------------------------------------ HTTP
    /**
     * GET /api/findings?study=  -> the study's findings (every status) and its latest run.
     * POST /api/findings/refresh -> runs every rule now and diffs the findings (admins).
     */
    static void handle(HttpExchange ex) throws IOException {
        Access.Principal p = App.principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        if (!t.ready()) { App.json(ex, 503, Map.of("error", "not ready")); return; }
        String path = ex.getRequestURI().getPath().replaceAll("/+$", "");
        try {
            if (path.endsWith("/refresh")) {
                if (!"POST".equals(ex.getRequestMethod())) { App.json(ex, 405, Map.of("error", "Use POST")); return; }
                if (!p.admin()) { App.json(ex, 403, Map.of("error", "Only an admin can run the rules now; they run on their own every day.")); return; }
                App.json(ex, 200, Map.of("runs", refresh(t, "manual by " + p.user())));
                return;
            }
            String study = App.param(ex, "study");
            if (study == null || !t.studyIds().contains(study)) { App.json(ex, 404, Map.of("error", "No study " + study + " in this tenant")); return; }
            App.json(ex, 200, list(t, study, p));
        } catch (Exception e) {
            App.log("findings: " + e);
            App.json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    // ------------------------------------------------------------------ the daily run
    private static ScheduledExecutorService daily;

    /** Every day at 00:05 in CT_TIMEZONE, re-runs the rules for every ready tenant (rules such as query-open-too-long change with the date alone). */
    static synchronized void startDaily() {
        if (daily != null) return;
        daily = Executors.newSingleThreadScheduledExecutor(r -> { Thread th = new Thread(r, "findings-daily"); th.setDaemon(true); return th; });
        scheduleNext();
    }

    private static void scheduleNext() {
        ZonedDateTime now = ZonedDateTime.now(App.ZONE);
        ZonedDateTime next = now.toLocalDate().atTime(0, 5).atZone(App.ZONE);
        if (!next.isAfter(now)) next = now.toLocalDate().plusDays(1).atTime(0, 5).atZone(App.ZONE);
        long delay = Duration.between(now, next).toMillis();
        App.log("findings: next daily run " + next);
        daily.schedule(() -> {
            try {
                for (Tenant t : Tenant.ALL.values()) if (t.ready()) refreshQuietly(t, "daily");
            } finally {
                scheduleNext();
            }
        }, delay, TimeUnit.MILLISECONDS);
    }
}
