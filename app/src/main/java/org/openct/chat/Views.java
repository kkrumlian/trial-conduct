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

    /** Each view and the read-only tool it draws. None of them is an unblinding tool (checked at class load). */
    static final Map<String, String> VIEWS = new LinkedHashMap<>();
    static {
        VIEWS.put("subject_timeline", "subject_timeline");
        VIEWS.put("deviations", "deviation_log");
        VIEWS.put("site_scorecard", "site_scorecard");
        VIEWS.put("visits_due", "visits_due");
        VIEWS.put("adverse_events", "adverse_events");
        VIEWS.put("study_overview", "study_overview");
        for (String tool : VIEWS.values())
            if (Access.UNBLINDING_TOOLS.contains(tool)) throw new IllegalStateException("view tool " + tool + " unblinds");
    }

    /** Actions a panel may send, and the view each one opens. open_graph is handled in the page (it only navigates). */
    static final Map<String, String> ACTIONS = Map.of(
            "open_subject", "subject_timeline",
            "site_deviations", "deviations",
            "site_visits_due", "visits_due",
            "subject_adverse_events", "adverse_events");

    /** Arguments an action may carry; anything else in its context is dropped. */
    static final Set<String> ACTION_ARGS = Set.of("subject", "study", "site");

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
                The user sees the panel under your answer: keep the text short (the headline and the evidence that matters) and don't \
                repeat the table.""");
        ObjectNode schema = fn.putObject("parameters").put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode view = props.putObject("view").put("type", "string").put("description",
                "subject_timeline (needs subject), deviations, site_scorecard, visits_due, adverse_events, study_overview");
        ArrayNode e = view.putArray("enum");
        VIEWS.keySet().forEach(e::add);
        props.putObject("subject").put("type", "string").put("description", "Subject key, e.g. S01-1011 (subject_timeline; optional for adverse_events)");
        props.putObject("study").put("type", "string").put("description", "Study ID; omit for the selected study");
        props.putObject("site").put("type", "string").put("description", "Site ID, e.g. S03; omit for all sites");
        props.putObject("days_ahead").put("type", "integer").put("description", "visits_due: how far ahead to look (default 14)");
        props.putObject("serious_only").put("type", "boolean").put("description", "adverse_events: only serious events");
        schema.putArray("required").add("view");
        ObjectNode def = App.M.createObjectNode().put("type", "function");
        def.set("function", fn);
        return def;
    }

    /** A rendered panel: the tool result (for the model) and the A2UI messages (for the page). */
    record Panel(Map<String, Object> result, ArrayNode messages, String title) {
        boolean ok() { return messages != null; }
    }

    static int seq = 0;
    static synchronized String newSurfaceId(String view) { return view + "-" + Long.toString(System.currentTimeMillis(), 36) + "-" + (seq++); }

    /** Runs the view's tool as {@code who} and builds the panel; on a tool error, the panel is null and the result says why. */
    static Panel render(Tenant t, Access.Principal who, String view, Map<String, Object> args) {
        String tool = VIEWS.get(view);
        if (tool == null) return new Panel(Map.of("error", "Unknown view '" + view + "'. Use one of " + VIEWS.keySet()), null, null);
        Map<String, Object> a = new HashMap<>(args == null ? Map.of() : args);
        a.remove("view");
        if (view.equals("subject_timeline") && (a.get("subject") == null || String.valueOf(a.get("subject")).isBlank()))
            return new Panel(Map.of("error", "subject_timeline needs a subject key"), null, null);
        Map<String, Object> result = Access.call(t.tools, tool, a, who);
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
        return new Panel(result, b.messages(), title);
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
                b.metric("m_total", "Deviations", r.path("total").asLong(), site == null ? study : study + " · site " + site, "neutral"),
                b.metric("m_open", "Open", r.path("open").asLong(), "not resolved", r.path("open").asLong() > 0 ? "warn" : "ok"),
                b.metric("m_imp", "Important", important, "class IMPORTANT", important > 0 ? "err" : "ok")));
        b.table("table", null, List.of(
                col("subject", "Subject", "subject"), col("site", "Site", "text"), col("category", "Category", "code"),
                col("class", "Class", "code"), col("visit", "Visit", "text"), col("occurredOn", "Occurred", "date"),
                col("reportedOn", "Reported", "date"), col("resolvedOn", "Resolved", "date"), col("daysOpen", "Days open", "number"),
                col("text", "Description", "long"), col("evidence", "Evidence", "key")),
                "open_subject", List.of("subject"), r.path("truncated").asBoolean() ? "Showing the first 100 of " + r.path("total").asLong() + "." : null);
        b.root(b.heading("Protocol deviations" + (site == null ? "" : " at " + site)), metrics, "table");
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
                b.metric("m_over", "Overdue", overdue, "window closed, no visit", overdue > 0 ? "err" : "ok"),
                b.metric("m_now", "Due now", now, "window open", now > 0 ? "warn" : "ok"),
                b.metric("m_up", "Upcoming", up, "within " + (a.get("days_ahead") == null ? 14 : a.get("days_ahead")) + " days", "neutral")));
        b.table("table", null, List.of(
                col("status", "Status", "status"), col("subject", "Subject", "subject"), col("site", "Site", "text"), col("visit", "Visit", "text"),
                col("windowOpens", "Window opens", "date"), col("windowCloses", "Window closes", "date"), col("missedVisitReported", "Missed visit reported", "bool")),
                "open_subject", List.of("subject"), r.path("truncated").asBoolean() ? "Showing the first 200." : null);
        b.root(b.heading("Visits due" + (site == null ? "" : " at " + site)), metrics, "table");
        return "Visits due" + (site == null ? "" : " " + site);
    }

    static String adverseEvents(Builder b, JsonNode r, Map<String, Object> a, Access.Principal who) {
        b.data.set("rows", r.path("events"));
        String subject = str(a.get("subject")), site = str(a.get("site"));
        long total = r.path("total").asLong(), serious = r.path("serious").asLong(), te = r.path("treatmentEmergent").asLong();
        String metrics = b.row("metrics", List.of(
                b.metric("m_total", "Adverse events", total, r.path("study").asText(), "neutral"),
                b.metric("m_ser", "Serious", serious, "SAEs", serious > 0 ? "err" : "ok"),
                b.metric("m_te", "Treatment-emergent", te, "on or after day 0", "neutral")));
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
        b.root(b.heading(sid + (st.path("title").isTextual() ? " · " + st.path("title").asText() : "")), b.row("metrics", cards), "table");
        return "Overview " + sid;
    }

    static String lastVersion(JsonNode versions) {
        return versions.size() == 0 ? "" : "latest " + versions.get(versions.size() - 1).path("version").asText();
    }

    static String pretty(String code) {
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String str(Object o) { return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o); }

    static ObjectNode path(String p) { return App.M.createObjectNode().put("@path", p); }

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

        String metric(String id, String label, long value, String detail, String tone) {
            custom(id, "MetricCard", o -> o.put("label", label).put("value", value).put("detail", detail == null ? "" : detail).put("tone", tone));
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

    static ObjectNode panelJson(Panel p) {
        ObjectNode o = App.M.createObjectNode();
        o.put("surfaceId", p.messages().get(0).path("createSurface").path("surfaceId").asText());
        o.put("title", p.title());
        o.set("messages", p.messages());
        return o;
    }
}
