package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.util.*;

/**
 * Answers drawn as UI: A2UI v1.0 messages (https://a2ui.org) that the chat page renders with its own components.
 * <p>
 * The model never writes UI or data itself. It picks a view with the {@code show_view} tool; this class runs the
 * matching read-only tool as the signed-in user (through {@link Access#call}, so blinding applies exactly as it does
 * to the tool), and builds the A2UI messages from that result. A panel therefore shows only what the tool returned
 * to this user, and only components from two catalogs: the A2UI basic catalog and the Trial Conduct catalog
 * ({@code static/a2ui-catalog.js}): MetricCard, DataTable and SubjectTimeline.
 * <p>
 * Buttons and table rows send actions to POST /api/ui/action, which maps each action name to a view and renders it
 * the same way. Panels are saved with the chat answer (as their A2UI messages) and replayed when the chat is opened.
 */
final class Views {
    private Views() { }

    static final String BASIC = "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json";
    static final String CATALOG = "https://trialconduct.com/a2ui/catalogs/trial-conduct/v1.json";

    /** The tools the monitoring visit prep pack (view visit_prep) draws on, besides one fixed read for open queries. */
    static final List<String> PREP_TOOLS = List.of("visits_due", "deviation_log", "adverse_events", "safety_reporting_status", "site_scorecard");

    /** Each view and the read-only tool it draws. None of them is an unblinding tool (checked at class load). */
    static final Map<String, String> VIEWS = new LinkedHashMap<>();
    static {
        VIEWS.put("subject_timeline", "subject_timeline");
        VIEWS.put("deviations", "deviation_log");
        VIEWS.put("site_scorecard", "site_scorecard");
        VIEWS.put("visits_due", "visits_due");
        VIEWS.put("adverse_events", "adverse_events");
        VIEWS.put("study_overview", "study_overview");
        VIEWS.put("visit_prep", "visits_due");   // composite: also PREP_TOOLS and a fixed open-queries query
        VIEWS.put("findings", "run_rule_checks");   // the stored findings (Findings.java), from the same rules
        VIEWS.put("amendment_impact", "run_rule_checks");   // a saved what-if (WhatIfViews.java): rules run in a sandbox
        VIEWS.put("whatif_subject", "subject_timeline");    // one subject with a what-if's effects on them
        VIEWS.put("amendment_draft", "schedule_of_activities");   // a drafted amendment, editable, not run (WhatIfDraft.java)
        VIEWS.put("whatif_compare", "run_rule_checks");     // two saved what-ifs side by side (WhatIfViews.java)
        VIEWS.put("transition_watch", "study_overview");    // the study's move onto its newest protocol version (TransitionWatch.java)
        for (String tool : VIEWS.values())
            if (Access.UNBLINDING_TOOLS.contains(tool)) throw new IllegalStateException("view tool " + tool + " unblinds");
        for (String tool : PREP_TOOLS)
            if (Access.UNBLINDING_TOOLS.contains(tool)) throw new IllegalStateException("visit prep tool " + tool + " unblinds");
    }

    /** Arguments a view keeps (and a pin stores); anything else is dropped. */
    static Map<String, Object> cleanArgs(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (in == null) return out;
        for (String k : List.of("subject", "study", "site")) {
            String v = str(in.get(k));
            if (v != null && v.length() <= 80) out.put(k, v);
        }
        if (WhatIf.validId(str(in.get("whatif")))) out.put("whatif", str(in.get("whatif")));
        if (WhatIf.validId(str(in.get("draft")))) out.put("draft", str(in.get("draft")));
        if (WhatIf.validId(str(in.get("against")))) out.put("against", str(in.get("against")));
        Object d = in.get("days_ahead");
        if (d != null) try { out.put("days_ahead", Math.max(0, Math.min(365, Long.parseLong(String.valueOf(d).replaceAll("\\.0+$", ""))))); } catch (NumberFormatException ignored) { }
        if (Boolean.parseBoolean(String.valueOf(in.get("serious_only")))) out.put("serious_only", true);
        return out;
    }

    /** Actions a panel may send, and the view each one opens. open_graph is handled in the page (it only navigates). */
    static final Map<String, String> ACTIONS = Map.ofEntries(
            Map.entry("open_subject", "subject_timeline"),
            Map.entry("site_deviations", "deviations"),
            Map.entry("site_visits_due", "visits_due"),
            Map.entry("subject_adverse_events", "adverse_events"),
            Map.entry("site_visit_prep", "visit_prep"),
            Map.entry("study_findings", "findings"),
            Map.entry("open_whatif", "amendment_impact"),
            Map.entry("open_whatif_subject", "whatif_subject"),
            Map.entry("open_draft", "amendment_draft"),
            Map.entry("compare_whatif", "whatif_compare"),
            Map.entry("study_transition", "transition_watch"));

    /** Arguments an action may carry; anything else in its context is dropped. */
    static final Set<String> ACTION_ARGS = Set.of("subject", "study", "site", "whatif", "draft", "against");

    /** Fields that would show treatment assignment. Blinded panels never carry them, whatever a tool returns. */
    static final Set<String> ARM_FIELDS = Set.of("arm", "arms", "armName", "byArm", "onlyForArms", "product", "products",
            "treatment", "treatmentCode", "regimen", "doseAmount", "dose", "doses", "kit", "kits", "kitNumber", "lotNumber");

    /** The tool definition the chat model gets (not offered over /mcp: other clients can't draw this catalog). */
    static ObjectNode definition() {
        ObjectNode fn = App.M.createObjectNode().put("name", "show_view").put("description", """
                Show a result to the user as an interactive panel in the chat: metric cards, a sortable and filterable table, or one \
                subject's visit timeline, with buttons to drill in (open a subject, a site's deviations). Use it when the answer is a list \
                (deviations, visits due, adverse events, sites) or one subject's history. It returns the same data as the matching tool \
                (subject_timeline, deviation_log, site_scorecard, visits_due, adverse_events, study_overview), so don't call that tool too. \
                transition_watch shows, once an amendment is in effect, subjects not yet re-consented, visits held under an older \
                version and lagging sites. whatif_compare puts two saved what-ifs side by side. \
                findings is the study's findings list: every rule result kept over time (open, new since the last run, resolved), \
                for "what's open", "what's new", "what changed since yesterday". \
                visit_prep is a monitoring visit prep pack for one site ("prepare my S01 visit"): a checklist the user ticks off of overdue \
                and due visits, open deviations, adverse events and late safety reports, open queries and data quality gaps. \
                The user sees the panel under your answer: keep the text short (the headline and the evidence that matters) and don't \
                repeat the table.""");
        ObjectNode schema = fn.putObject("parameters").put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode view = props.putObject("view").put("type", "string").put("description",
                "subject_timeline (needs subject), deviations, site_scorecard, visits_due, adverse_events, study_overview, visit_prep (needs site), findings, "
                + "amendment_impact (needs whatif: a saved what-if's id), whatif_subject (needs subject and whatif), amendment_draft (needs draft: a draft's id), "
                + "whatif_compare (needs whatif and against: two saved what-ifs), transition_watch (the study's move onto its newest protocol version)");
        ArrayNode e = view.putArray("enum");
        VIEWS.keySet().forEach(e::add);
        props.putObject("subject").put("type", "string").put("description", "Subject key, e.g. S01-1011 (subject_timeline; optional for adverse_events)");
        props.putObject("study").put("type", "string").put("description", "Study ID; omit for the selected study");
        props.putObject("site").put("type", "string").put("description", "Site ID, e.g. S03; omit for all sites");
        props.putObject("days_ahead").put("type", "integer").put("description", "visits_due: how far ahead to look (default 14)");
        props.putObject("whatif").put("type", "string").put("description", "amendment_impact, whatif_subject: the id of a saved what-if");
        props.putObject("draft").put("type", "string").put("description", "amendment_draft: the id of a drafted amendment");
        props.putObject("against").put("type", "string").put("description", "whatif_compare: the second saved what-if's id");
        props.putObject("serious_only").put("type", "boolean").put("description", "adverse_events: only serious events");
        schema.putArray("required").add("view");
        ObjectNode def = App.M.createObjectNode().put("type", "function");
        def.set("function", fn);
        return def;
    }

    /** A rendered panel: the tool result (for the model) and the A2UI messages (for the page). */
    record Panel(Map<String, Object> result, ArrayNode messages, String title, String view, Map<String, Object> args) {
        Panel(Map<String, Object> result, ArrayNode messages, String title) { this(result, messages, title, null, null); }
        boolean ok() { return messages != null; }
    }

    static int seq = 0;
    static synchronized String newSurfaceId(String view) { return view + "-" + Long.toString(System.currentTimeMillis(), 36) + "-" + (seq++); }

    /** Runs the view's tool as {@code who} and builds the panel; on a tool error, the panel is null and the result says why. */
    static Panel render(Tenant t, Access.Principal who, String view, Map<String, Object> args) {
        String tool = VIEWS.get(view);
        if (tool == null) return new Panel(Map.of("error", "Unknown view '" + view + "'. Use one of " + VIEWS.keySet()), null, null);
        Map<String, Object> a = cleanArgs(args);
        if (view.equals("subject_timeline") && a.get("subject") == null)
            return new Panel(Map.of("error", "subject_timeline needs a subject key"), null, null);
        if (view.equals("visit_prep")) return visitPrep(t, who, a);
        if (view.equals("findings")) return findings(t, who, a);
        if (view.equals("amendment_impact")) return WhatIfViews.impact(t, who, a);
        if (view.equals("whatif_subject")) return WhatIfViews.subject(t, who, a);
        if (view.equals("amendment_draft")) return WhatIfDraft.panel(t, who, a);
        if (view.equals("whatif_compare")) return WhatIfViews.compare(t, who, a);
        if (view.equals("transition_watch")) return TransitionWatch.panel(t, who, a);
        Map<String, Object> result = Access.call(t.toolsFor(a), tool, a, who);
        if (result.containsKey("error")) return new Panel(result, null, null);
        JsonNode r = App.M.valueToTree(result);
        if (!who.unblinded()) r = scrub(r);
        String id = newSurfaceId(view);
        Builder b = new Builder(id);
        String title = switch (view) {
            case "subject_timeline" -> subjectTimeline(b, r, who);
            case "deviations" -> deviations(b, r, a);
            case "site_scorecard" -> siteScorecard(b, r);
            case "visits_due" -> visitsDue(b, r, a);
            case "adverse_events" -> adverseEvents(b, r, a, who);
            case "study_overview" -> studyOverview(b, r);
            default -> throw new IllegalStateException(view);
        };
        return new Panel(result, b.messages(), title, view, a);
    }

    /** Removes every field that could show treatment assignment, at any depth (blinded users). */
    static JsonNode scrub(JsonNode n) {
        if (n.isObject()) {
            ObjectNode o = App.M.createObjectNode();
            n.fields().forEachRemaining(e -> {
                if (ARM_FIELDS.contains(e.getKey())) o.put(e.getKey(), "blinded");
                else o.set(e.getKey(), scrub(e.getValue()));
            });
            return o;
        }
        if (n.isArray()) {
            ArrayNode a = App.M.createArrayNode();
            for (JsonNode x : n) a.add(scrub(x));
            return a;
        }
        return n;
    }

    // ------------------------------------------------------------------ views
    static String subjectTimeline(Builder b, JsonNode r, Access.Principal who) {
        JsonNode head = r.path("subject");
        String subject = head.path("subject").asText();
        String key = subject.contains("|") ? subject.substring(subject.indexOf('|') + 1) : subject;
        String study = subject.contains("|") ? subject.substring(0, subject.indexOf('|')) : "";
        String site = head.path("site").asText("");
        ObjectNode data = b.data;
        data.set("subject", head);
        data.set("consents", r.path("consents"));
        data.set("visits", r.path("visits"));
        data.set("adverseEvents", r.path("adverseEvents"));
        data.set("deviations", r.path("deviations"));
        data.set("queries", r.path("queries"));
        data.set("nextVisits", r.path("nextVisits"));
        b.custom("timeline", "SubjectTimeline", o -> {
            o.set("subject", path("/subject"));
            o.set("consents", path("/consents"));
            o.set("visits", path("/visits"));
            o.set("adverseEvents", path("/adverseEvents"));
            o.set("deviations", path("/deviations"));
            o.set("queries", path("/queries"));
            o.set("nextVisits", path("/nextVisits"));
            o.put("showArm", who.unblinded());
        });
        List<String> buttons = new ArrayList<>();
        buttons.add(b.button("b_graph", "Open in graph", "open_graph", Map.of("subject", key), true));
        if (r.path("adverseEvents").size() > 0) buttons.add(b.button("b_ae", "Adverse events", "subject_adverse_events", Map.of("subject", key, "study", study), false));
        if (!site.isEmpty()) buttons.add(b.button("b_site", "Deviations at " + site, "site_deviations", Map.of("site", site, "study", study), false));
        b.root(b.heading("Subject " + key + (study.isEmpty() ? "" : " · " + study)), "timeline", b.row("actions", buttons));
        return "Subject " + key;
    }

    static String deviations(Builder b, JsonNode r, Map<String, Object> a) {
        String study = r.path("study").asText(), site = str(a.get("site"));
        b.data.set("rows", r.path("deviations"));
        long important = r.path("byClass").path("IMPORTANT").asLong(0);
        String metrics = b.row("metrics", List.of(
                b.metric("m_total", "Deviations", r.path("total").asLong(), site == null ? study : study + " · site " + site, "neutral", all()),
                b.metric("m_open", "Open", r.path("open").asLong(), "not resolved", r.path("open").asLong() > 0 ? "warn" : "ok", blankF("resolvedOn")),
                b.metric("m_imp", "Important", important, "class IMPORTANT", important > 0 ? "err" : "ok", eq("class", "IMPORTANT"))));
        b.table("table", null, List.of(
                col("subject", "Subject", "subject"), col("site", "Site", "text"), col("category", "Category", "code"),
                col("class", "Class", "code"), col("visit", "Visit", "text"), col("occurredOn", "Occurred", "date"),
                col("reportedOn", "Reported", "date"), col("resolvedOn", "Resolved", "date"), col("daysOpen", "Days open", "number"),
                col("text", "Description", "long"), col("evidence", "Evidence", "key")),
                "open_subject", List.of("subject"), r.path("truncated").asBoolean() ? "Showing the first 100 of " + r.path("total").asLong() + "." : null);
        if (site != null) b.root(b.heading("Protocol deviations at " + site), metrics, "table",
                b.row("actions", List.of(b.button("b_prep", "Prepare a visit to " + site, "site_visit_prep", Map.of("site", site, "study", study), false))));
        else b.root(b.heading("Protocol deviations"), metrics, "table");
        return "Deviations " + study + (site == null ? "" : " " + site);
    }

    static String siteScorecard(Builder b, JsonNode r) {
        b.data.set("rows", r.path("sites"));
        b.table("table", null, List.of(
                col("site", "Site", "text"), col("name", "Name", "text"), col("subjects", "Subjects", "number"), col("visits", "Visits", "number"),
                col("outOfWindow", "Out of window", "number"), col("outOfWindowUnreported", "OOW unreported", "flag"),
                col("missedVisitsUnreported", "Missed unreported", "flag"), col("missingForms", "Missing forms", "flag"),
                col("openQueries", "Open queries", "number"), col("queriesOver30Days", "Queries >30d", "flag"),
                col("changesWithoutReason", "Changes w/o reason", "flag"), col("adverseEvents", "AEs", "number"),
                col("seriousAdverseEvents", "SAEs", "number"), col("deviations", "Deviations", "number"), col("importantDeviations", "Important", "flag")),
                "site_deviations", List.of("site"), "Click a site to see its deviations.");
        b.data.put("study", r.path("study").asText());
        b.root(b.heading("Site scorecard · " + r.path("study").asText()), "table");
        return "Site scorecard " + r.path("study").asText();
    }

    static String visitsDue(Builder b, JsonNode r, Map<String, Object> a) {
        b.data.set("rows", r.path("visits"));
        JsonNode s = r.path("summary");
        long overdue = s.path("overdue").asLong(0), now = s.path("due now").asLong(0), up = s.path("upcoming").asLong(0);
        String site = str(a.get("site"));
        String metrics = b.row("metrics", List.of(
                b.metric("m_over", "Overdue", overdue, "window closed, no visit", overdue > 0 ? "err" : "ok", eq("status", "overdue")),
                b.metric("m_now", "Due now", now, "window open", now > 0 ? "warn" : "ok", eq("status", "due now")),
                b.metric("m_up", "Upcoming", up, "within " + (a.get("days_ahead") == null ? 14 : a.get("days_ahead")) + " days", "neutral", eq("status", "upcoming"))));
        b.table("table", null, List.of(
                col("status", "Status", "status"), col("subject", "Subject", "subject"), col("site", "Site", "text"), col("visit", "Visit", "text"),
                col("windowOpens", "Window opens", "date"), col("windowCloses", "Window closes", "date"), col("missedVisitReported", "Missed visit reported", "bool")),
                "open_subject", List.of("subject"), r.path("truncated").asBoolean() ? "Showing the first 200." : null);
        String vstudy = str(a.get("study"));
        if (site != null && vstudy != null) b.root(b.heading("Visits due at " + site), metrics, "table",
                b.row("actions", List.of(b.button("b_prep", "Prepare a visit to " + site, "site_visit_prep", Map.of("site", site, "study", vstudy), false))));
        else b.root(b.heading("Visits due" + (site == null ? "" : " at " + site)), metrics, "table");
        return "Visits due" + (site == null ? "" : " " + site);
    }

    static String adverseEvents(Builder b, JsonNode r, Map<String, Object> a, Access.Principal who) {
        b.data.set("rows", r.path("events"));
        String subject = str(a.get("subject")), site = str(a.get("site"));
        long total = r.path("total").asLong(), serious = r.path("serious").asLong(), te = r.path("treatmentEmergent").asLong();
        String metrics = b.row("metrics", List.of(
                b.metric("m_total", "Adverse events", total, r.path("study").asText(), "neutral", all()),
                b.metric("m_ser", "Serious", serious, "SAEs", serious > 0 ? "err" : "ok", eq("serious", true)),
                b.metric("m_te", "Treatment-emergent", te, "on or after day 0", "neutral", eq("treatmentEmergent", true))));
        List<ObjectNode> cols = new ArrayList<>(List.of(
                col("subject", "Subject", "subject"), col("site", "Site", "text"), col("term", "Preferred term", "text"),
                col("startedOn", "Started", "date"), col("endedOn", "Ended", "date"), col("serious", "Serious", "flagbool"),
                col("severity", "Severity", "code"), col("grade", "Grade", "number"), col("causality", "Causality", "code"),
                col("outcome", "Outcome", "code"), col("treatmentEmergent", "TE", "bool"), col("evidence", "Evidence", "key")));
        if (who.unblinded()) cols.add(3, col("arm", "Arm", "text"));
        b.table("table", null, cols, "open_subject", List.of("subject"), r.path("truncated").asBoolean() ? "Showing the first 100 of " + total + "." : null);
        String scope = subject != null ? " · " + subject : site != null ? " at " + site : "";
        b.root(b.heading((Boolean.TRUE.equals(a.get("serious_only")) ? "Serious adverse events" : "Adverse events") + scope), metrics, "table");
        return "Adverse events" + scope;
    }

    static String studyOverview(Builder b, JsonNode r) {
        JsonNode st = r.path("study");
        String sid = st.path("studyId").asText();
        long subjects = 0;
        for (JsonNode x : r.path("subjectsByStatus")) subjects += x.path("subjects").asLong();
        List<String> cards = new ArrayList<>();
        cards.add(b.metric("m_subj", "Subjects", subjects, sid, "neutral"));
        cards.add(b.metric("m_sites", "Sites", r.path("subjectsBySite").size(), "with subjects", "neutral"));
        cards.add(b.metric("m_pv", "Protocol versions", r.path("protocolVersions").size(), lastVersion(r.path("protocolVersions")), "neutral"));
        int i = 0;
        for (JsonNode x : r.path("subjectsByStatus")) if (i++ < 4) cards.add(b.metric("m_st" + i, pretty(x.path("status").asText()), x.path("subjects").asLong(), "subjects", "neutral"));
        b.data.set("rows", r.path("subjectsBySite"));
        b.table("table", "Subjects by site", List.of(col("site", "Site", "text"), col("name", "Name", "text"), col("subjects", "Subjects", "number"),
                col("randomized", "Randomized", "number"), col("screenFailed", "Screen failed", "number")),
                "site_visits_due", List.of("site"), "Click a site to see its visits due.");
        b.data.put("study", sid);
        b.root(b.heading(sid + (st.path("title").isTextual() ? " · " + st.path("title").asText() : "")), b.row("metrics", cards), "table",
                b.row("actions", List.of(b.button("b_find", "Findings", "study_findings", Map.of("study", sid), false))));
        return "Overview " + sid;
    }

    // ------------------------------------------------------------------ findings
    private static final List<String> STATUS_ORDER = List.of("open", "actioned", "dismissed", "resolved");

    /** The study's stored findings (Findings.java): metric cards for open, new and just resolved, and every finding in a table. */
    @SuppressWarnings("unchecked")
    static Panel findings(Tenant t, Access.Principal who, Map<String, Object> a) {
        String sid = t.studyFor(a);
        if (sid == null) return new Panel(Map.of("error", "No study in this tenant."), null, null);
        if (a.get("study") != null && !sid.equalsIgnoreCase(String.valueOf(a.get("study"))) && !sid.toLowerCase().contains(String.valueOf(a.get("study")).toLowerCase()))
            return new Panel(Map.of("error", "No study matches '" + a.get("study") + "'."), null, null);
        Map<String, Object> res = Findings.list(t, sid, who);
        List<Map<String, Object>> rows = new ArrayList<>((List<Map<String, Object>>) res.get("findings"));
        rows.sort(Comparator.comparing((Map<String, Object> r) -> STATUS_ORDER.indexOf(String.valueOf(r.get("status"))))
                .thenComparing(r -> "Violation".equals(r.get("severity")) ? 0 : 1)
                .thenComparing(r -> String.valueOf(r.get("lastSeenOn")), Comparator.reverseOrder())
                .thenComparing(r -> String.valueOf(r.get("rule"))).thenComparing(r -> String.valueOf(r.get("focus"))));
        Map<String, Object> run = (Map<String, Object>) res.get("lastRun");
        long open = 0, viol = 0, fresh = 0, resolved = 0;
        for (var r : rows) {
            boolean o = "open".equals(r.get("status"));
            if (o) open++;
            if (o && "Violation".equals(r.get("severity"))) viol++;
            if (Boolean.TRUE.equals(r.get("new"))) fresh++;
            if (Boolean.TRUE.equals(r.get("justResolved"))) resolved++;
            r.put("openViolation", o && "Violation".equals(r.get("severity")));
        }
        String surface = newSurfaceId("findings");
        Builder b = new Builder(surface);
        b.data.set("rows", App.M.valueToTree(rows));
        b.data.put("study", sid);
        String when = run == null ? "not run yet" : "last run " + String.valueOf(run.get("ranAt")).replace('T', ' ').replaceAll("\\.\\d+Z$", " UTC")
                + " (" + run.get("trigger") + "), as of " + run.get("asOf");
        String metrics = b.row("metrics", List.of(
                b.metric("m_open", "Open", open, "not yet resolved", open > 0 ? "warn" : "ok", eq("status", "open")),
                b.metric("m_viol", "Open violations", viol, "severity Violation", viol > 0 ? "err" : "ok", eq("openViolation", true)),
                b.metric("m_new", "New", fresh, "opened by the last run", fresh > 0 ? "warn" : "ok", eq("new", true)),
                b.metric("m_res", "Resolved", resolved, "by the last run", "ok", eq("justResolved", true)),
                b.metric("m_all", "All findings", rows.size(), "every status", "neutral", all())));
        b.table("table", null, List.of(
                col("status", "Status", "status"), col("severity", "Severity", "code"), col("title", "Rule", "text"),
                col("subject", "Subject", "subject"), col("focus", "About", "key"), col("detail", "Detail", "long"),
                col("firstSeenOn", "First seen", "date"), col("lastSeenOn", "Last seen", "date"), col("resolvedOn", "Resolved", "date"),
                col("daysOpen", "Days", "number"), col("evidence", "Evidence", "long")),
                "open_subject", List.of("subject"), "Rules " + when + ". Click a row with a subject to open it.");
        b.root(b.heading("Findings · " + sid), metrics, "table");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("as_of", res.get("as_of"));
        result.put("study", sid);
        result.put("lastRun", run);
        result.put("byStatus", res.get("byStatus"));
        result.put("new", fresh);
        result.put("resolvedByLastRun", resolved);
        result.put("openFindings", rows.stream().filter(r -> "open".equals(r.get("status"))).limit(60)
                .map(r -> Map.of("rule", r.get("rule"), "severity", r.get("severity"), "focus", r.get("focus"), "detail", String.valueOf(r.get("detail")),
                        "firstSeenOn", String.valueOf(r.get("firstSeenOn")), "new", r.get("new"))).toList());
        return new Panel(result, b.messages(), "Findings " + sid, "findings", Map.of("study", sid));
    }

    // ------------------------------------------------------------------ monitoring visit prep pack
    /** Open data queries at one site of one study (no values: only where the query sits and how old it is). */
    static final String OPEN_QUERIES = """
            MATCH (qy:DataQuery)-[:QUERY_STATUS]->(:QueryStatus {code: 'QUERY_OPEN'}), (qy)-[:RAISED_ON]->(iv)-[:VALUE_FOR]->(i),
                  (fi:FormInstance)-[:HAS_ITEM_VALUE]->(iv), (fi)-[:COLLECTED_AT]->(o)-[:FOR_SUBJECT]->(s:StudySubject {studyId: $sid}),
                  (s)-[:ENROLLED_AT]->(:Site {siteId: $site}), (o)-[:OCCURRENCE_OF]->(v)
            RETURN s.studyId + '|' + s.subjectKey AS subject, v.oid AS visit, i.oid AS item, qy.key AS query, qy.openedOn AS openedOn,
                   duration.inDays(qy.openedOn, $asOf).days AS daysOpen
            ORDER BY openedOn, query LIMIT 300""";

    /**
     * A checklist for a monitoring visit to one site: visits overdue or due, open deviations, serious or ongoing adverse
     * events, serious events whose reporting is late, open queries and the site's data quality gaps. Each tool runs as
     * {@code who}, so blinding applies; ticks are saved per user, tenant, study and site ({@link Workspace}).
     */
    static Panel visitPrep(Tenant t, Access.Principal who, Map<String, Object> a) {
        String site = str(a.get("site"));
        if (site == null) return new Panel(Map.of("error", "visit_prep needs a site, e.g. S01"), null, null);
        Map<String, Object> q = new HashMap<>();
        q.put("site", site);
        if (a.get("study") != null) q.put("study", a.get("study"));
        Map<String, Object> devR = Access.call(t.toolsFor(q), "deviation_log", q, who);
        if (devR.containsKey("error")) return new Panel(devR, null, null);
        String sid = String.valueOf(devR.get("study"));
        Tools tools = t.tools.at(t.asOf(sid));
        q.put("study", sid);
        JsonNode score = null;
        Map<String, Object> scoreR = Access.call(tools, "site_scorecard", Map.of("study", sid), who);
        for (JsonNode x : App.M.valueToTree(scoreR).path("sites")) if (site.equalsIgnoreCase(x.path("site").asText())) score = x;
        if (score == null) return new Panel(Map.of("error", "No site " + site + " with subjects in " + sid + "."), null, null);
        site = score.path("site").asText();
        q.put("site", site);
        Map<String, Object> dueArgs = new HashMap<>(q);
        dueArgs.put("days_ahead", a.getOrDefault("days_ahead", 14L));
        JsonNode due = tree(Access.call(tools, "visits_due", dueArgs, who), who);
        JsonNode dev = tree(devR, who);
        JsonNode aes = tree(Access.call(tools, "adverse_events", q, who), who);
        JsonNode saf = tree(Access.call(tools, "safety_reporting_status", q, who), who);
        JsonNode queries = App.M.valueToTree(t.db.read(OPEN_QUERIES, Map.of("sid", sid, "site", site, "asOf", tools.asOf())));

        ArrayNode sections = App.M.createArrayNode();
        Map<String, Object> summary = new LinkedHashMap<>();
        ArrayNode s1 = section(sections, "visits", "Visits overdue or due", "Chase each with the site; an overdue visit needs a missed-visit deviation.");
        for (JsonNode v : due.path("visits")) {
            String st = v.path("status").asText();
            if (st.equals("upcoming")) continue;
            boolean over = st.equals("overdue");
            item(s1, "visit|" + v.path("subject").asText() + "|" + v.path("visit").asText(), short_(v.path("subject").asText()) + " · " + v.path("visit").asText() + " " + st,
                    "window " + v.path("windowOpens").asText() + " to " + v.path("windowCloses").asText()
                            + (over && !v.path("missedVisitReported").asBoolean() ? " · no missed-visit deviation on file" : ""),
                    v.path("subject").asText(), over ? "err" : "warn", null);
        }
        ArrayNode s2 = section(sections, "deviations", "Open protocol deviations", "Check the corrective action and whether each can be closed.");
        for (JsonNode d : dev.path("deviations")) {
            if (!d.path("resolvedOn").isNull() && !d.path("resolvedOn").isMissingNode()) continue;
            item(s2, "dev|" + d.path("evidence").asText(), short_(d.path("subject").asText()) + " · " + pretty(d.path("category").asText().replaceFirst("^DEV_", "")),
                    (d.path("class").isTextual() ? pretty(d.path("class").asText()) + " · " : "") + "open " + d.path("daysOpen").asText("?") + " days"
                            + (d.path("visit").isTextual() ? " · " + d.path("visit").asText() : ""),
                    d.path("subject").asText(), "IMPORTANT".equals(d.path("class").asText()) ? "err" : "warn", d.path("evidence").asText(null));
        }
        ArrayNode s3 = section(sections, "safety", "Adverse events and safety reporting", "Serious or ongoing events, and serious events reported late or not yet.");
        Set<String> late = new HashSet<>();
        for (JsonNode e : saf.path("events")) {
            String sp = e.path("sponsorStatus").asText(), rg = e.path("regulatorStatus").asText("");
            boolean bad = !sp.equals("on time") || rg.startsWith("overdue") || rg.equals("reported late") || rg.equals("due");
            if (!bad) continue;
            late.add(e.path("evidence").asText());
            item(s3, "report|" + e.path("evidence").asText(), short_(e.path("subject").asText()) + " · SAE report " + sp + (rg.isEmpty() ? "" : " · regulator " + rg),
                    e.path("term").asText("") + " · aware " + e.path("awareOn").asText("?"), e.path("subject").asText(), "err", e.path("evidence").asText(null));
        }
        for (JsonNode e : aes.path("events")) {
            boolean serious = e.path("serious").asBoolean(), ongoing = e.path("endedOn").isNull() || e.path("endedOn").isMissingNode();
            if (!serious && !ongoing) continue;
            item(s3, "ae|" + e.path("evidence").asText(), short_(e.path("subject").asText()) + " · " + (serious ? "SAE: " : "AE: ") + e.path("term").asText(e.path("verbatim").asText("")),
                    "started " + e.path("startedOn").asText("?") + (ongoing ? " · ongoing" : " · ended " + e.path("endedOn").asText())
                            + (e.path("severity").isTextual() ? " · " + pretty(e.path("severity").asText()) : ""),
                    e.path("subject").asText(), serious ? "err" : "warn", e.path("evidence").asText(null));
        }
        ArrayNode s4 = section(sections, "queries", "Open data queries", "Review with the coordinator; queries over 30 days old first.");
        for (JsonNode x : queries)
            item(s4, "query|" + x.path("query").asText(), short_(x.path("subject").asText()) + " · " + x.path("item").asText() + " at " + x.path("visit").asText(),
                    "open " + x.path("daysOpen").asText("?") + " days, since " + x.path("openedOn").asText("?"), x.path("subject").asText(),
                    x.path("daysOpen").asLong() > 30 ? "err" : "warn", x.path("query").asText(null));
        ArrayNode s5 = section(sections, "quality", "Data quality at the site", "From the site scorecard.");
        long missing = score.path("missingForms").asLong(), noReason = score.path("changesWithoutReason").asLong(),
                oow = score.path("outOfWindowUnreported").asLong(), missed = score.path("missedVisitsUnreported").asLong();
        if (missing > 0) item(s5, "dq|missingForms", missing + " expected form" + (missing == 1 ? "" : "s") + " missing on completed visits", "source data to verify", null, "warn", null);
        if (noReason > 0) item(s5, "dq|changesWithoutReason", noReason + " value change" + (noReason == 1 ? "" : "s") + " without a reason", "audit trail", null, "warn", null);
        if (oow > 0) item(s5, "dq|outOfWindowUnreported", oow + " out-of-window visit" + (oow == 1 ? "" : "s") + " with no deviation", "needs a deviation", null, "err", null);
        if (missed > 0) item(s5, "dq|missedVisitsUnreported", missed + " missed visit" + (missed == 1 ? "" : "s") + " with no deviation", "needs a deviation", null, "err", null);
        for (JsonNode sec : sections) summary.put(sec.path("title").asText(), sec.path("items").size());

        String surface = newSurfaceId("visit_prep");
        Builder b = new Builder(surface);
        b.data.set("sections", sections);
        b.data.set("done", Workspace.prepState(t, who, sid, site));
        String metrics = b.row("metrics", List.of(
                b.metric("m_visits", "Visits to chase", s1.size(), "overdue or due now", s1.size() > 0 ? "warn" : "ok", eq("section", "visits")),
                b.metric("m_dev", "Open deviations", s2.size(), "not resolved", s2.size() > 0 ? "warn" : "ok", eq("section", "deviations")),
                b.metric("m_safety", "Safety items", s3.size(), late.isEmpty() ? "serious or ongoing AEs" : late.size() + " late SAE report" + (late.size() == 1 ? "" : "s"), late.isEmpty() ? (s3.size() > 0 ? "warn" : "ok") : "err", eq("section", "safety")),
                b.metric("m_q", "Open queries", s4.size(), "at " + site, s4.size() > 0 ? "warn" : "ok", eq("section", "queries")),
                b.metric("m_dq", "Data quality", s5.size(), "gaps to check", s5.size() > 0 ? "warn" : "ok", eq("section", "quality"))));
        final String siteF = site;
        b.custom("checklist", "Checklist", o -> {
            o.put("study", sid).put("site", siteF).put("asOf", tools.asOf().toString());
            o.set("sections", path("/sections"));
            o.set("done", path("/done"));
            o.putObject("itemAction").put("name", "open_subject").put("study", sid);
        });
        String buttons = b.row("actions", List.of(
                b.button("b_dev", "All deviations at " + site, "site_deviations", Map.of("site", site, "study", sid), false),
                b.button("b_due", "Visits due at " + site, "site_visits_due", Map.of("site", site, "study", sid), false)));
        b.root(b.heading("Monitoring visit prep · " + site + " · " + sid), metrics, "checklist", buttons);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("as_of", tools.asOf().toString());
        result.put("study", sid);
        result.put("site", site);
        result.put("itemsBySection", summary);
        result.put("sections", App.M.convertValue(sections, List.class));
        Map<String, Object> args = new LinkedHashMap<>(a);
        args.put("study", sid);
        args.put("site", site);
        return new Panel(result, b.messages(), "Visit prep " + site, "visit_prep", args);
    }

    static JsonNode tree(Map<String, Object> r, Access.Principal who) {
        JsonNode n = App.M.valueToTree(r);
        return who.unblinded() ? n : scrub(n);
    }

    static ArrayNode section(ArrayNode sections, String id, String title, String hint) {
        ObjectNode s = sections.addObject().put("id", id).put("title", title).put("hint", hint);
        return s.putArray("items");
    }

    static void item(ArrayNode items, String id, String label, String detail, String subject, String tone, String evidence) {
        if (items.size() >= 200) return;
        ObjectNode o = items.addObject().put("id", id).put("label", label).put("detail", detail).put("tone", tone);
        if (subject != null && !subject.isBlank()) o.put("subject", subject);
        if (evidence != null) o.put("evidence", evidence);
    }

    static String short_(String key) { return key.contains("|") ? key.substring(key.indexOf('|') + 1) : key; }

    static String lastVersion(JsonNode versions) {
        return versions.size() == 0 ? "" : "latest " + versions.get(versions.size() - 1).path("version").asText();
    }

    static String pretty(String code) {
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String str(Object o) { return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o); }

    static ObjectNode path(String p) { return App.M.createObjectNode().put("@path", p); }

    /** Drill-down filters for metric cards: all rows, rows whose key equals a value, rows whose key is empty. */
    static ObjectNode all() { return App.M.createObjectNode().put("all", true); }
    static ObjectNode eq(String key, String value) { return App.M.createObjectNode().put("key", key).put("equals", value); }
    static ObjectNode eq(String key, boolean value) { return App.M.createObjectNode().put("key", key).put("equals", value); }
    static ObjectNode blankF(String key) { return App.M.createObjectNode().put("key", key).put("blank", true); }

    static ObjectNode col(String key, String label, String type) {
        return App.M.createObjectNode().put("key", key).put("label", label).put("type", type);
    }

    // ------------------------------------------------------------------ A2UI messages
    /** Builds one surface: createSurface, updateComponents, updateDataModel. */
    static final class Builder {
        final String surfaceId;
        final ArrayNode components = App.M.createArrayNode();
        final ObjectNode data = App.M.createObjectNode();

        Builder(String surfaceId) { this.surfaceId = surfaceId; }

        ObjectNode basic(String id, String type) {
            ObjectNode o = components.addObject().put("id", id).put("component", type).put("@catalogId", BASIC);
            return o;
        }

        void custom(String id, String type, java.util.function.Consumer<ObjectNode> props) {
            ObjectNode o = components.addObject().put("id", id).put("component", type);
            props.accept(o);
        }

        String heading(String text) {
            basic("heading", "Text").put("text", "**" + text.replace("*", "") + "**").put("variant", "body");
            return "heading";
        }

        String row(String id, List<String> children) {
            ObjectNode o = basic(id, "Row");
            ArrayNode c = o.putArray("children");
            children.forEach(c::add);
            o.put("align", "start");
            return id;
        }

        void root(String... children) {
            ObjectNode o = basic("root", "Column");
            ArrayNode c = o.putArray("children");
            for (String x : children) c.add(x);
            o.put("align", "stretch");
        }

        String metric(String id, String label, long value, String detail, String tone) { return metric(id, label, value, detail, tone, null); }

        /** A metric card; with a filter, clicking it filters the panel's table to the rows it counts (drill-down). */
        String metric(String id, String label, long value, String detail, String tone, ObjectNode filter) {
            custom(id, "MetricCard", o -> {
                o.put("label", label).put("value", value).put("detail", detail == null ? "" : detail).put("tone", tone);
                if (filter != null) o.set("filter", filter);
            });
            return id;
        }

        String button(String id, String label, String action, Map<String, String> context, boolean primary) {
            basic(id + "_t", "Text").put("text", label);
            ObjectNode o = basic(id, "Button").put("child", id + "_t").put("variant", primary ? "primary" : "default");
            ObjectNode ev = o.putObject("action").putObject("event").put("name", action);
            ObjectNode ctx = ev.putObject("context");
            context.forEach(ctx::put);
            return id;
        }

        void table(String id, String title, List<ObjectNode> columns, String rowAction, List<String> rowKeys, String note) {
            custom(id, "DataTable", o -> {
                if (title != null) o.put("title", title);
                o.set("columns", App.M.valueToTree(columns));
                o.set("rows", path("/rows"));
                if (rowAction != null) {
                    ObjectNode ra = o.putObject("rowAction").put("name", rowAction);
                    ArrayNode k = ra.putArray("keys");
                    rowKeys.forEach(k::add);
                }
                if (note != null) o.put("note", note);
            });
        }

        ArrayNode messages() {
            // a row action carries the study (set after the table was added for some views)
            for (JsonNode c : components)
                if (c.has("rowAction") && data.has("study")) ((ObjectNode) c.get("rowAction")).put("study", data.get("study").asText());
            ArrayNode out = App.M.createArrayNode();
            out.addObject().put("version", "1.0").putObject("createSurface").put("surfaceId", surfaceId).put("catalogId", CATALOG);
            ObjectNode uc = out.addObject().put("version", "1.0").putObject("updateComponents").put("surfaceId", surfaceId);
            uc.set("components", components);
            ObjectNode dm = out.addObject().put("version", "1.0").putObject("updateDataModel").put("surfaceId", surfaceId);
            dm.set("value", data);
            return out;
        }
    }

    // ------------------------------------------------------------------ POST /api/ui/action
    /**
     * A button or row in a panel: {name, context, chatId?, after?}. Runs the view the action names as the signed-in user
     * and returns {panel: {surfaceId, title, messages}}. With a chatId, the panel is also saved to that chat, after the
     * answer it came from (message index {@code after}), so it is there when the chat is opened again.
     */
    static void action(HttpExchange ex) throws IOException {
        Access.Principal who = App.principal(ex);
        if (who == null) return;
        if (!"POST".equals(ex.getRequestMethod())) { App.json(ex, 405, Map.of("error", "Use POST")); return; }
        Tenant t = Tenant.of(who);
        if (!t.ready()) { App.json(ex, 503, Map.of("error", "not ready")); return; }
        JsonNode body;
        try { body = App.M.readTree(ex.getRequestBody()); } catch (Exception e) { App.json(ex, 400, Map.of("error", "Invalid JSON")); return; }
        String name = body.path("name").asText("");
        String view = ACTIONS.get(name);
        if (name.equals("run_whatif")) { runWhatIf(ex, t, who, body); return; }
        if (view == null) { App.json(ex, 400, Map.of("error", "Unknown action '" + name + "'")); return; }
        Map<String, Object> args = new HashMap<>();
        body.path("context").fields().forEachRemaining(e -> {
            if (ACTION_ARGS.contains(e.getKey()) && e.getValue().isTextual() && !e.getValue().asText().isBlank()) args.put(e.getKey(), e.getValue().asText());
        });
        if (args.get("subject") instanceof String s && s.contains("|")) {   // keys come as STUDY|SUBJECT in tool results
            args.putIfAbsent("study", s.substring(0, s.indexOf('|')));
            args.put("subject", s.substring(s.indexOf('|') + 1));
        }
        Panel p = render(t, who, view, args);
        if (!p.ok()) { App.json(ex, 422, Map.of("error", String.valueOf(p.result().get("error")))); return; }
        ObjectNode panel = panelJson(p);
        String chatId = body.path("chatId").asText("");
        if (!chatId.isBlank()) {
            ObjectNode c = Chats.get(t, who, chatId);
            int after = body.path("after").asInt(-1);
            if (c != null && after >= 0 && after < c.path("messages").size() && c.path("messages").get(after).path("role").asText().equals("assistant")) {
                ObjectNode m = (ObjectNode) c.path("messages").get(after);
                ArrayNode ui = m.has("ui") ? (ArrayNode) m.get("ui") : m.putArray("ui");
                if (ui.size() < 12) { ui.add(panel); Chats.save(t, who, c); }
            }
        }
        App.log("ui action " + name + " " + args + " by " + who.user() + " (" + who.role() + ")");
        App.json(ex, 200, Map.of("panel", panel));
    }

    /** Run what-if on a draft panel: {context: {study, draft, delta: the edited delta as JSON}}. Admins only; about 20 s. */
    private static void runWhatIf(HttpExchange ex, Tenant t, Access.Principal who, JsonNode body) throws IOException {
        JsonNode c = body.path("context");
        try {
            Panel p = WhatIfDraft.runAction(t, who, c.path("study").asText(null), c.path("draft").asText(null),
                    c.path("delta").isTextual() ? c.path("delta").asText() : null);
            if (!p.ok()) { App.json(ex, 422, Map.of("error", String.valueOf(p.result().get("error")))); return; }
            App.log("ui action run_whatif " + c.path("draft").asText() + " by " + who.user());
            App.json(ex, 200, Map.of("panel", panelJson(p)));
        } catch (Imports.UserError e) {
            App.json(ex, e.status, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            App.log("what-if failed: " + e);
            App.json(ex, 500, Map.of("error", "The what-if failed: " + e.getMessage()));
        }
    }

    static ObjectNode panelJson(Panel p) {
        ObjectNode o = App.M.createObjectNode();
        o.put("surfaceId", p.messages().get(0).path("createSurface").path("surfaceId").asText());
        o.put("title", p.title());
        if (p.view() != null) {   // what the panel shows, so it can be pinned and re-run (never the data itself)
            ObjectNode q = o.putObject("query").put("view", p.view());
            q.set("args", App.M.valueToTree(p.args()));
        }
        o.set("messages", p.messages());
        return o;
    }
}
