package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

import static org.openct.chat.Views.*;

/**
 * The Amendment What-If panels, kept out of Views.java to keep that file readable. Both draw a saved what-if
 * ({@link WhatIf#load}); nothing here runs the sandbox again, so a pinned impact panel shows the run it was pinned from.
 * <ul>
 *   <li>{@code amendment_impact}: metric cards (would have avoided, new findings, re-consent, procedures, window moves)
 *       that filter one table; rows with a subject open {@code whatif_subject} in the drawer.</li>
 *   <li>{@code whatif_subject}: the subject's timeline with the draft's effects on them under it.</li>
 * </ul>
 * Results pass through {@link WhatIf#forViewer} first, so blinded users never see planned doses or unblinding details.
 */
final class WhatIfViews {
    private WhatIfViews() { }

    static final String SCOPE = "Based on known subjects and their scheduled visits only: no enrollment, dropout or supply forecast.";

    static Panel missing(String why) { return new Panel(Map.of("error", why), null, null); }

    /** A saved what-if as {@code who} may see it, or null. */
    static Map<String, Object> record(Tenant t, Access.Principal who, Map<String, Object> a) {
        if (!WhatIf.ENABLED) return null;
        Map<String, Object> r = WhatIf.load(t, str(a.get("study")), str(a.get("whatif")));
        return r == null ? null : WhatIf.forViewer(r, who);
    }

    @SuppressWarnings("unchecked")
    static Panel impact(Tenant t, Access.Principal who, Map<String, Object> a) {
        Map<String, Object> r = record(t, who, a);
        if (r == null) return missing("No saved what-if " + a.get("whatif") + (a.get("study") == null ? "" : " for " + a.get("study")) + ".");
        String sid = String.valueOf(r.get("study")), id = String.valueOf(r.get("id"));
        List<Map<String, Object>> rows = impactRows(r);
        long avoided = rows.stream().filter(x -> "Would have avoided".equals(x.get("kind"))).count();
        long fresh = rows.stream().filter(x -> "New finding".equals(x.get("kind"))).count();
        long reconsent = rows.stream().filter(x -> "Re-consent".equals(x.get("kind"))).count();
        long moves = rows.stream().filter(x -> x.get("window") != null).count();
        long procOld = 0, procNew = 0;
        for (var x : WhatIf.rows(r.get("workload"))) {
            long n = ((Number) x.get("procedures")).longValue();
            if ("new".equals(x.get("version"))) procNew += n; else procOld += n;
        }
        long added = procNew - procOld;
        Builder b = new Builder(newSurfaceId("amendment_impact"));
        b.data.set("rows", App.M.valueToTree(rows));
        b.data.put("study", sid);
        String metrics = b.row("metrics", List.of(
                b.metric("m_avoid", "Would have avoided", avoided, "past findings, in hindsight", avoided > 0 ? "ok" : "neutral", eq("kind", "Would have avoided")),
                b.metric("m_new", "New findings", fresh, "from the effective date", fresh > 0 ? "warn" : "ok", eq("kind", "New finding")),
                b.metric("m_consent", "Must re-consent", reconsent, "active subjects", reconsent > 0 ? "warn" : "ok", eq("kind", "Re-consent")),
                b.metric("m_proc", "Procedures", added, (added >= 0 ? "+" : "") + added + " (" + procOld + " → " + procNew + ") on remaining visits",
                        added > 0 ? "warn" : "neutral", eq("kind", "Procedures")),
                b.metric("m_window", "Window moves", moves, "visits moving in or out of window", moves > 0 ? "neutral" : "ok", blankNot("window")),
                b.metric("m_all", "All", rows.size(), "every row", "neutral", all())));
        b.table("table", null, List.of(
                col("kind", "Kind", "text"), col("site", "Site", "text"), col("subject", "Subject", "subject"), col("what", "What", "text"),
                col("detail", "Detail", "long"), col("daysToNext", "Days to next visit", "number"), col("change", "Change", "number")),
                "open_whatif_subject", List.of("subject", "whatif"),
                "Click a row with a subject to see the draft's effect on them. " + SCOPE);
        String head = "Amendment impact · " + sid + " " + r.get("newVersion") + " (draft) vs " + r.get("baseVersion");
        b.basic("changes", "Text").put("variant", "body").put("text", "Changes: " + String.join("; ", changes(r)) + notes(r));
        b.basic("meta", "Text").put("variant", "caption").put("text", meta(r));
        ObjectNode top = b.basic("top", "Column");   // a Column keeps the caption under the changes, not beside them
        top.putArray("children").add("changes").add("meta");
        top.put("align", "start");
        List<String> parts = new ArrayList<>(List.of(b.heading(head), "top", metrics));
        String cmp = compareButtons(t, who, b, sid, id);
        if (cmp != null) parts.add(cmp);
        parts.add("table");
        b.root(parts.toArray(String[]::new));
        Map<String, Object> result = new LinkedHashMap<>(WhatIf.headline(r));
        result.put("note", "New findings are what the decision costs (from the effective date). Would have avoided is hindsight: "
                + "evidence for the change, not findings that close. " + SCOPE);
        result.put("topNewFindings", rows.stream().filter(x -> "New finding".equals(x.get("kind"))).limit(20)
                .map(x -> Map.of("rule", x.get("what"), "focus", String.valueOf(x.get("focus")))).toList());
        result.put("reconsentBySite", countBy(rows, "Re-consent"));
        return new Panel(result, b.messages(), "What-if " + r.get("newVersion") + " " + sid, "amendment_impact", Map.of("study", sid, "whatif", id));
    }

    /** One table for the whole impact: findings avoided and new, subjects to re-consent, procedures per site and visit. */
    static List<Map<String, Object>> impactRows(Map<String, Object> r) {
        String id = String.valueOf(r.get("id"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (var f : WhatIf.rows(r.get("findingRows"))) {
            String lens = String.valueOf(f.get("lens"));
            boolean window = "visit-out-of-window".equals(f.get("rule"));
            String kind = switch (lens) {
                case "avoided" -> "Would have avoided";
                case "forwardNew" -> "New finding";
                case "hindsightNew" -> window ? "Would have caused" : null;   // a narrower window, seen in hindsight
                default -> null;                                              // forwardClosed is part of avoided
            };
            if (kind == null) continue;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kind", kind);
            x.put("site", f.get("site"));
            x.put("subject", f.get("subject"));
            x.put("what", f.get("title"));
            x.put("detail", (f.get("detail") == null ? "" : f.get("detail") + " · ") + f.get("focus"));
            x.put("daysToNext", null);
            x.put("change", null);
            x.put("rule", f.get("rule"));
            x.put("focus", f.get("focus"));
            x.put("window", window ? ("avoided".equals(lens) ? "into window" : "out of window") : null);
            x.put("whatif", id);
            out.add(x);
        }
        for (var c : WhatIf.rows(r.get("reconsent"))) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kind", "Re-consent");
            x.put("site", c.get("site"));
            x.put("subject", c.get("subject"));
            x.put("what", "Consent to " + r.get("newVersion"));
            Object consented = c.get("consented");
            String next = c.get("nextVisit") == null ? "no scheduled visit left" : "next visit " + c.get("nextVisit");
            x.put("detail", pretty(String.valueOf(c.get("status"))) + "; consented to " + (consented instanceof List<?> l && !l.isEmpty() ? String.join(", ", l.stream().map(String::valueOf).toList()) : "nothing on record") + "; " + next);
            x.put("daysToNext", c.get("daysToNext"));
            x.put("change", null);
            x.put("window", null);
            x.put("whatif", id);
            out.add(x);
        }
        Map<String, long[]> perVisit = new TreeMap<>();   // site|visit -> {visits old, procedures old, visits new, procedures new}
        for (var w : WhatIf.rows(r.get("workload"))) {
            long[] v = perVisit.computeIfAbsent(w.get("site") + "|" + w.get("visit"), k -> new long[4]);
            int o = "new".equals(w.get("version")) ? 2 : 0;
            v[o] += ((Number) w.get("visits")).longValue();
            v[o + 1] += ((Number) w.get("procedures")).longValue();
        }
        for (var e : perVisit.entrySet()) {
            long[] v = e.getValue();
            if (v[1] == v[3] && v[0] == v[2]) continue;
            String[] sv = e.getKey().split("\\|", 2);
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kind", "Procedures");
            x.put("site", "null".equals(sv[0]) ? null : sv[0]);
            x.put("subject", null);
            x.put("what", sv[1]);
            x.put("detail", v[0] + " → " + v[2] + " visits, " + v[1] + " → " + v[3] + " procedures (remaining from the effective date)");
            x.put("daysToNext", null);
            x.put("change", v[3] - v[1]);
            x.put("window", null);
            x.put("whatif", id);
            out.add(x);
        }
        // re-consent first by days to the next visit; the rest as built
        out.sort(Comparator.comparing((Map<String, Object> x) -> List.of("Re-consent", "New finding", "Would have avoided", "Would have caused", "Procedures").indexOf(String.valueOf(x.get("kind"))))
                .thenComparing(x -> x.get("daysToNext") == null ? Long.MAX_VALUE : ((Number) x.get("daysToNext")).longValue())
                .thenComparing(x -> String.valueOf(x.get("site"))).thenComparing(x -> String.valueOf(x.get("subject"))));
        return out;
    }

    /** One subject: their timeline, with the draft's effects on them under the header. */
    static Panel subject(Tenant t, Access.Principal who, Map<String, Object> a) {
        Map<String, Object> r = record(t, who, a);
        if (r == null) return missing("No saved what-if " + a.get("whatif") + ".");
        String subject = str(a.get("subject"));
        if (subject == null) return missing("whatif_subject needs a subject key");
        String sid = String.valueOf(r.get("study"));
        String full = subject.contains("|") ? subject : sid + "|" + subject;
        Map<String, Object> q = new HashMap<>(Map.of("subject", full.substring(full.indexOf('|') + 1), "study", sid));
        Map<String, Object> tl = Access.call(t.toolsFor(q), "subject_timeline", q, who);
        if (tl.containsKey("error")) return new Panel(tl, null, null);
        JsonNode tr = App.M.valueToTree(tl);
        if (!who.unblinded()) tr = scrub(tr);
        List<Map<String, Object>> mine = new ArrayList<>();
        for (var x : impactRows(r)) if (full.equals(x.get("subject"))) mine.add(x);
        Builder b = new Builder(newSurfaceId("whatif_subject"));
        subjectTimeline(b, tr, who);
        b.data.set("rows", App.M.valueToTree(mine));
        b.data.put("study", sid);
        String effects = mine.isEmpty() ? "The draft changes nothing recorded for this subject; their remaining visits follow the new schedule."
                : mine.size() + " effect" + (mine.size() == 1 ? "" : "s") + " for this subject.";
        b.basic("draft_head", "Text").put("variant", "body").put("text", "**Under draft " + r.get("newVersion") + "** (effective " + r.get("effectiveFrom") + "): "
                + String.join("; ", changes(r)) + ".");
        b.basic("draft_note", "Text").put("variant", "caption").put("text", effects);
        b.table("draft", null, List.of(col("kind", "Kind", "text"), col("what", "What", "text"), col("detail", "Detail", "long"),
                col("daysToNext", "Days to next visit", "number")), null, List.of(), null);
        ObjectNode top = b.basic("draft_top", "Column");   // the note under the heading, not beside it
        top.putArray("children").add("draft_head").add("draft_note");
        top.put("align", "start");
        // the timeline view built a root; put the draft section right under its heading
        for (JsonNode c : b.components)
            if ("root".equals(c.path("id").asText())) {
                ArrayNode ch = (ArrayNode) c.get("children");
                ch.insert(1, "draft_top");
                ch.insert(2, "draft");
            }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("subject", full);
        result.put("whatif", r.get("id"));
        result.put("effects", mine.stream().map(x -> Map.of("kind", x.get("kind"), "what", String.valueOf(x.get("what")), "detail", String.valueOf(x.get("detail")))).toList());
        return new Panel(result, b.messages(), "Draft " + r.get("newVersion") + " · " + short_(full), "whatif_subject",
                Map.of("study", sid, "subject", short_(full), "whatif", String.valueOf(r.get("id"))));
    }

    // ------------------------------------------------------------------ comparing two runs (F9)
    /** Buttons that compare this run with the study's other recent runs (up to three), or null when there are none. */
    static String compareButtons(Tenant t, Access.Principal who, Builder b, String sid, String id) {
        List<String> ids = new ArrayList<>();
        int n = 0;
        for (var h : WhatIf.list(t, sid, who)) {
            if (id.equals(h.get("id"))) continue;
            if (n == 3) break;
            String when = String.valueOf(h.get("ranAt")).replace('T', ' ');
            when = when.length() >= 16 ? when.substring(5, 16) : when;
            ids.add(b.button("cmp" + n++, "Compare with " + h.get("newVersion") + " · " + when, "compare_whatif",
                    Map.of("study", sid, "whatif", id, "against", String.valueOf(h.get("id"))), false));
        }
        return ids.isEmpty() ? null : b.row("compare", ids);
    }

    /** whatif_compare: two saved runs side by side, measure by measure (whatif is the first, against the second). */
    static Panel compare(Tenant t, Access.Principal who, Map<String, Object> a) {
        Map<String, Object> ra = record(t, who, a);
        Map<String, Object> rb = record(t, who, Map.of("study", a.getOrDefault("study", ""), "whatif", String.valueOf(a.get("against"))));
        if (ra == null || rb == null) return missing("Compare needs two saved what-ifs of the same study (whatif and against).");
        if (!String.valueOf(ra.get("study")).equals(String.valueOf(rb.get("study")))) return missing("Those what-ifs are for different studies.");
        String sid = String.valueOf(ra.get("study"));
        Map<String, long[]> m = new LinkedHashMap<>();   // group|measure -> {a, b}
        tally(m, impactRows(ra), ra, 0);
        tally(m, impactRows(rb), rb, 1);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var e : m.entrySet()) {
            String[] gm = e.getKey().split("\\|", 2);
            long[] v = e.getValue();
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("group", gm[0]);
            x.put("measure", gm[1]);
            x.put("a", v[0]);
            x.put("b", v[1]);
            x.put("diff", v[1] - v[0]);
            x.put("differs", v[0] != v[1]);
            rows.add(x);
        }
        List<String> order = List.of("Headline", "New findings", "Would have avoided", "Re-consent by site");
        rows.sort(Comparator.comparing((Map<String, Object> x) -> order.indexOf(String.valueOf(x.get("group"))))
                .thenComparing(x -> "Headline".equals(x.get("group")) ? "" : String.valueOf(x.get("measure"))));
        Builder b = new Builder(newSurfaceId("whatif_compare"));
        b.data.set("rows", App.M.valueToTree(rows));
        b.data.put("study", sid);
        String la = label(ra), lb = label(rb);
        long differ = rows.stream().filter(x -> Boolean.TRUE.equals(x.get("differs"))).count();
        String metrics = b.row("metrics", List.of(
                b.metric("m_head", "Headline", rows.stream().filter(x -> "Headline".equals(x.get("group"))).count(), "the impact panel's cards", "neutral", eq("group", "Headline")),
                b.metric("m_new", "New findings by rule", rows.stream().filter(x -> "New findings".equals(x.get("group"))).count(), "rules", "neutral", eq("group", "New findings")),
                b.metric("m_avoid", "Avoided by rule", rows.stream().filter(x -> "Would have avoided".equals(x.get("group"))).count(), "rules", "neutral", eq("group", "Would have avoided")),
                b.metric("m_site", "Re-consent by site", rows.stream().filter(x -> "Re-consent by site".equals(x.get("group"))).count(), "sites", "neutral", eq("group", "Re-consent by site")),
                b.metric("m_diff", "Differ", differ, "measures where the drafts differ", differ > 0 ? "warn" : "ok", eq("differs", true)),
                b.metric("m_all", "All", rows.size(), "every measure", "neutral", all())));
        b.table("table", null, List.of(col("group", "Group", "text"), col("measure", "Measure", "text"),
                col("a", "A: " + ra.get("newVersion"), "number"), col("b", "B: " + rb.get("newVersion"), "number"), col("diff", "B − A", "number")),
                null, List.of(), "A is " + la + ". B is " + lb + ". " + SCOPE);
        List<String> warn = new ArrayList<>();
        for (String k : List.of("asOf", "baseVersion", "coreCommit"))
            if (!Objects.equals(ra.get(k), rb.get(k))) warn.add(k + " differs (" + ra.get(k) + " vs " + rb.get(k) + ")");
        b.basic("a_txt", "Text").put("variant", "body").put("text", "**A** " + ra.get("newVersion") + ", effective " + ra.get("effectiveFrom") + ": " + String.join("; ", changes(ra)));
        b.basic("b_txt", "Text").put("variant", "body").put("text", "**B** " + rb.get("newVersion") + ", effective " + rb.get("effectiveFrom") + ": " + String.join("; ", changes(rb)));
        b.basic("w_txt", "Text").put("variant", "caption").put("text", warn.isEmpty() ? "Same data as-of date, base version and core commit: the numbers compare like for like."
                : "Not like for like: " + String.join("; ", warn) + ".");
        ObjectNode top = b.basic("top", "Column");
        top.putArray("children").add("a_txt").add("b_txt").add("w_txt");
        top.put("align", "start");
        String back = b.row("open", List.of(
                b.button("open_a", "Open A", "open_whatif", Map.of("study", sid, "whatif", String.valueOf(ra.get("id"))), false),
                b.button("open_b", "Open B", "open_whatif", Map.of("study", sid, "whatif", String.valueOf(rb.get("id"))), false)));
        b.root(b.heading("Compare what-ifs · " + sid + " A " + ra.get("newVersion") + " vs B " + rb.get("newVersion")), "top", metrics, back, "table");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("a", WhatIf.headline(ra));
        result.put("b", WhatIf.headline(rb));
        result.put("differences", rows.stream().filter(x -> Boolean.TRUE.equals(x.get("differs"))).limit(40).toList());
        if (!warn.isEmpty()) result.put("caveat", "Not like for like: " + String.join("; ", warn));
        return new Panel(result, b.messages(), "Compare " + ra.get("newVersion") + " vs " + rb.get("newVersion") + " " + sid, "whatif_compare",
                Map.of("study", sid, "whatif", String.valueOf(ra.get("id")), "against", String.valueOf(rb.get("id"))));
    }

    private static void tally(Map<String, long[]> m, List<Map<String, Object>> rows, Map<String, Object> r, int i) {
        for (String k : List.of("Would have avoided", "New findings", "Must re-consent", "Procedures added", "Window moves"))
            m.computeIfAbsent("Headline|" + k, x -> new long[2]);
        for (var x : rows) {
            String kind = String.valueOf(x.get("kind"));
            switch (kind) {
                case "Would have avoided" -> { m.computeIfAbsent("Headline|Would have avoided", k -> new long[2])[i]++;
                    m.computeIfAbsent("Would have avoided|" + x.get("what"), k -> new long[2])[i]++; }
                case "New finding" -> { m.computeIfAbsent("Headline|New findings", k -> new long[2])[i]++;
                    m.computeIfAbsent("New findings|" + x.get("what"), k -> new long[2])[i]++; }
                case "Re-consent" -> { m.computeIfAbsent("Headline|Must re-consent", k -> new long[2])[i]++;
                    m.computeIfAbsent("Re-consent by site|" + (x.get("site") == null ? "no site" : x.get("site")), k -> new long[2])[i]++; }
                default -> { }
            }
            if (x.get("window") != null) m.computeIfAbsent("Headline|Window moves", k -> new long[2])[i]++;
        }
        long old = 0, neu = 0;
        for (var w : WhatIf.rows(r.get("workload"))) {
            long n = ((Number) w.get("procedures")).longValue();
            if ("new".equals(w.get("version"))) neu += n; else old += n;
        }
        m.get("Headline|Procedures added")[i] = neu - old;
    }

    static String label(Map<String, Object> r) {
        return r.get("newVersion") + " run by " + r.get("ranBy") + " on " + String.valueOf(r.get("ranAt")).replace('T', ' ').replaceAll(":\\d\\d\\.\\d+Z$", " UTC")
                + " (what-if " + r.get("id") + ")";
    }

    // ------------------------------------------------------------------ text
    static String meta(Map<String, Object> r) {
        Map<?, ?> secs = r.get("seconds") instanceof Map<?, ?> m ? m : Map.of();
        return "Effective " + r.get("effectiveFrom") + " · data as of " + r.get("asOf") + " · core " + r.get("coreCommit")
                + " · run by " + r.get("ranBy") + " on " + String.valueOf(r.get("ranAt")).replace('T', ' ').replaceAll("\\.\\d+Z$", " UTC")
                + (secs.get("total") != null ? " in " + secs.get("total") + " s" : "") + " · what-if " + r.get("id");
    }

    @SuppressWarnings("unchecked")
    static List<String> changes(Map<String, Object> r) {
        if (r.get("amendment") instanceof Map<?, ?> a && a.get("changes") instanceof List<?> ch)
            return ch.stream().map(c -> String.valueOf(((Map<String, Object>) c).get("text"))).toList();
        return List.of();
    }

    @SuppressWarnings("unchecked")
    static String notes(Map<String, Object> r) {
        if (r.get("amendment") instanceof Map<?, ?> a && a.get("notes") instanceof List<?> n && !n.isEmpty())
            return ". Not applied: " + String.join("; ", n.stream().map(String::valueOf).toList());
        return "";
    }

    static Map<String, Long> countBy(List<Map<String, Object>> rows, String kind) {
        Map<String, Long> m = new TreeMap<>();
        for (var x : rows) if (kind.equals(x.get("kind"))) m.merge(String.valueOf(x.get("site")), 1L, Long::sum);
        return m;
    }

    /** Rows where a key is set (the catalog's filter has equals and blank; "not blank" is the window column's own values). */
    static ObjectNode blankNot(String key) { return App.M.createObjectNode().put("key", key).put("blank", false); }
}
