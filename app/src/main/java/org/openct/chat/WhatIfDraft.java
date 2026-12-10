package org.openct.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static org.openct.chat.Views.*;

/**
 * Drafting an amendment from chat (Amendment What-If, milestone 3).
 * <ul>
 *   <li>The chat tool {@code propose_amendment} turns the model's reading of a plain-language request into a delta
 *       (amendments/delta.schema.json), checks it against the study's current protocol and saves it as a draft. It never
 *       runs the sandbox: the user reviews the draft first.</li>
 *   <li>The {@code amendment_draft} panel shows the draft as editable rows (DeltaEditor in a2ui-catalog.js) with a
 *       Run what-if button. The button sends {@code run_whatif} with the edited delta; {@link #runAction} runs it
 *       ({@link WhatIf#run}, admins only) and answers with the impact panel.</li>
 * </ul>
 * Drafts are files: whatifs/{study}/drafts/{id}.json in the tenant's folder, with the request they came from and the
 * ids of the runs made from them.
 */
final class WhatIfDraft {
    private WhatIfDraft() { }

    static final List<String> TYPES = List.of("window", "addActivity", "removeActivity", "addVisit", "removeVisit", "dose", "eligibility");
    private static final Set<String> FIELDS = Set.of("type", "visit", "activity", "name", "day", "before", "after", "epoch", "arm",
            "activities", "plannedDose", "doseUnit", "criterion", "action", "text", "category");
    private static final Set<String> NUMBERS = Set.of("day", "before", "after", "plannedDose");

    /** Who is offered the tool: the people who can run what it drafts. */
    static boolean offered(Access.Principal p) { return WhatIf.ENABLED && WhatIf.mayRun(p); }

    // ------------------------------------------------------------------ the chat tool
    static ObjectNode definition() {
        ObjectNode fn = App.M.createObjectNode().put("name", "propose_amendment").put("description", """
                Draft a protocol amendment from the user's plain-language request ("widen the Week 8 window to ±7 days from \
                January"), as a list of changes to the study's current protocol version. It saves a draft and shows it to the user \
                as an editable panel with a Run what-if button. It never runs the what-if: the user checks the draft, edits it and \
                runs it. Call schedule_of_activities first if you need the visit and activity OIDs. Windows are in days: day is the \
                target day relative to the day-0 visit, before and after are the days allowed either side. If the user gives no \
                effective date, ask for one instead of guessing. After the call, say in a sentence or two what you drafted and \
                anything you were unsure of; don't repeat the panel.""");
        ObjectNode schema = fn.putObject("parameters").put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("study").put("type", "string").put("description", "Study ID; omit for the selected study");
        props.putObject("effectiveFrom").put("type", "string").put("description", "Date the amendment takes effect, YYYY-MM-DD");
        props.putObject("newVersion").put("type", "string").put("description", "Version ID for the draft, e.g. v3; omit for the next one");
        props.putObject("name").put("type", "string").put("description", "Short title of the amendment");
        props.putObject("rationale").put("type", "string").put("description", "Only if the user gave a reason, in their words; never make one up");
        ObjectNode change = props.putObject("changes").put("type", "array").put("description", "The changes, in order").putObject("items");
        change.put("type", "object");
        ObjectNode cp = change.putObject("properties");
        ArrayNode types = cp.putObject("type").put("type", "string").put("description", """
                window: change a visit's target day or window (visit, and day, before and/or after). \
                addActivity / removeActivity: a procedure at a visit (visit, activity OID; name for an activity the study doesn't have). \
                addVisit: a new visit (visit OID, name, day, before, after, activities). removeVisit: (visit). \
                dose: an arm's planned dose (arm OID, plannedDose, doseUnit). eligibility: (criterion, action add or remove, text, category).""")
                .putArray("enum");
        TYPES.forEach(types::add);
        cp.putObject("visit").put("type", "string").put("description", "Visit OID, e.g. SE.W8");
        cp.putObject("activity").put("type", "string").put("description", "Activity OID from schedule_of_activities, e.g. ACT.LB");
        cp.putObject("name").put("type", "string");
        cp.putObject("day").put("type", "number");
        cp.putObject("before").put("type", "number").put("description", "Days allowed before the target day");
        cp.putObject("after").put("type", "number").put("description", "Days allowed after the target day");
        cp.putObject("activities").put("type", "array").putObject("items").put("type", "string");
        cp.putObject("arm").put("type", "string");
        cp.putObject("plannedDose").put("type", "number");
        cp.putObject("doseUnit").put("type", "string");
        cp.putObject("criterion").put("type", "string");
        cp.putObject("action").put("type", "string").putArray("enum").add("add").add("remove");
        cp.putObject("text").put("type", "string");
        cp.putObject("category").put("type", "string").putArray("enum").add("inclusion").add("exclusion");
        change.putArray("required").add("type");
        schema.putArray("required").add("changes");
        ObjectNode def = App.M.createObjectNode().put("type", "function");
        def.set("function", fn);
        return def;
    }

    /** The tool call: a saved draft and its panel. {@code question} is the user's message, kept as the draft's source. */
    @SuppressWarnings("unchecked")
    static Panel propose(Tenant t, Access.Principal who, Map<String, Object> args, String question) {
        if (!offered(who)) return WhatIfViews.missing("Only an admin can draft a what-if.");
        String sid = t.studyFor(args);
        if (sid == null) return WhatIfViews.missing("Which study? Name it with study.");
        Design d = design(t, sid, who);
        if (d == null) return WhatIfViews.missing("Study " + sid + " has no protocol version in the graph.");
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("format", "open-ct-delta/1");
        delta.put("studyId", sid);
        delta.put("baseVersion", d.version);
        String nv = str(args.get("newVersion"));
        delta.put("newVersion", nv != null ? nv : nextVersion(d.version));
        delta.put("name", Optional.ofNullable(str(args.get("name"))).orElse("Protocol " + delta.get("newVersion") + " (draft)"));
        delta.put("effectiveFrom", str(args.get("effectiveFrom")));
        if (str(args.get("rationale")) != null) delta.put("rationale", str(args.get("rationale")));
        if (question != null && !question.isBlank()) delta.put("source", question.length() > 2000 ? question.substring(0, 2000) : question);
        List<Map<String, Object>> changes = new ArrayList<>();
        if (args.get("changes") instanceof List<?> l)
            for (Object o : l) if (o instanceof Map<?, ?> m) changes.add(resolve(clean((Map<String, Object>) m), d));
        delta.put("changes", changes);
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("id", WhatIf.newId());
        draft.put("study", sid);
        draft.put("createdBy", who.user());
        draft.put("createdAt", Instant.now().toString());
        draft.put("delta", delta);
        draft.put("runs", new ArrayList<>());
        try { save(t, draft); }
        catch (IOException e) { return WhatIfViews.missing("Couldn't save the draft: " + e.getMessage()); }
        App.log("what-if draft " + draft.get("id") + " for " + sid + " by " + who.user());
        return panel(t, who, Map.of("study", sid, "draft", draft.get("id")));
    }

    /** A change with only the fields the delta format knows, numbers as numbers and nothing empty. */
    static Map<String, Object> clean(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : in.entrySet()) {
            Object v = e.getValue();
            if (!FIELDS.contains(e.getKey()) || v == null || (v instanceof String s && s.isBlank())) continue;
            if (NUMBERS.contains(e.getKey()) && !(v instanceof Number)) {
                try { v = Double.parseDouble(String.valueOf(v).trim()); } catch (NumberFormatException x) { out.put(e.getKey(), v); continue; }
            }
            if (v instanceof Double dv && dv == Math.rint(dv) && !Double.isInfinite(dv)) v = dv.longValue();
            if (e.getKey().equals("activities") && v instanceof List<?> l && l.isEmpty()) continue;
            out.put(e.getKey(), v);
        }
        return out;
    }

    /** Visits and activities the model named by name ("Laboratory panel", "Week 16") become their OIDs. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> resolve(Map<String, Object> c, Design d) {
        if (!"addVisit".equals(c.get("type")) && c.get("visit") != null) c.put("visit", oid(String.valueOf(c.get("visit")), d.visits));
        if (c.get("activity") != null) c.put("activity", oid(String.valueOf(c.get("activity")), d.activities));
        if (c.get("activities") instanceof List<?> l) c.put("activities", l.stream().map(a -> oid(String.valueOf(a), d.activities)).toList());
        if (c.get("arm") != null) c.put("arm", oid(String.valueOf(c.get("arm")), d.arms));
        return c;
    }

    private static String oid(String named, List<Map<String, Object>> known) {
        for (var k : known) if (named.equals(k.get("oid"))) return named;
        for (var k : known)
            if (named.equalsIgnoreCase(String.valueOf(k.get("oid"))) || named.equalsIgnoreCase(String.valueOf(k.get("name")))) return String.valueOf(k.get("oid"));
        return named;
    }

    static String nextVersion(String v) {
        if (v != null && v.matches("[vV]\\d+")) return "v" + (Integer.parseInt(v.substring(1)) + 1);
        return (v == null ? "v" : v + "-") + "amend";
    }

    // ------------------------------------------------------------------ the protocol the draft amends
    /** The current version's visits (with windows and activities), the study's activities and, for unblinded users, arms. */
    record Design(String version, String effectiveFrom, List<Map<String, Object>> visits, List<Map<String, Object>> activities,
                  List<Map<String, Object>> arms) { }

    static Design design(Tenant t, String sid, Access.Principal who) {
        var vs = t.db.read("""
                MATCH (:Study {studyId: $s})-[:HAS_PROTOCOL_VERSION]->(pv:ProtocolVersion)
                WHERE NOT (:ProtocolVersion)-[:SUPERSEDES]->(pv)
                RETURN pv.versionId AS version, toString(pv.effectiveFrom) AS eff ORDER BY eff DESC LIMIT 1""", Map.of("s", sid));
        if (vs.isEmpty()) return null;
        String ver = String.valueOf(vs.get(0).get("version")), eff = str(vs.get(0).get("eff"));
        var visits = t.db.read("""
                MATCH (:Study {studyId: $s})-[:HAS_PROTOCOL_VERSION]->(pv:ProtocolVersion {versionId: $v})
                MATCH (v:PlannedVisit)-[:IN_PROTOCOL_VERSION]->(pv)
                OPTIONAL MATCH (tc:TimingConstraint)-[:CONSTRAINS]->(v)
                OPTIONAL MATCH (sa:ScheduledActivity)-[:AT_VISIT]->(v)
                OPTIONAL MATCH (sa)-[:OF_ACTIVITY]->(a:PlannedActivity)
                WITH v, tc, collect(DISTINCT a.oid) AS acts
                RETURN v.oid AS oid, v.name AS name, coalesce(v.isAnchor, false) AS anchor, tc.targetOffsetDays AS day,
                       tc.targetOffsetDays - tc.earliestOffsetDays AS before, tc.latestOffsetDays - tc.targetOffsetDays AS after, acts
                ORDER BY CASE WHEN v.isAnchor THEN 0 ELSE coalesce(tc.targetOffsetDays, 100000) END, oid""", Map.of("s", sid, "v", ver));
        var acts = t.db.read("""
                MATCH (a:PlannedActivity) WHERE a.key STARTS WITH $p
                RETURN DISTINCT a.oid AS oid, a.name AS name ORDER BY oid""", Map.of("p", "ACT|" + sid + "|"));
        List<Map<String, Object>> arms = List.of();
        if (who.unblinded())
            arms = t.db.read("""
                    MATCH (:Study {studyId: $s})-[:HAS_PROTOCOL_VERSION]->(pv:ProtocolVersion {versionId: $v})
                    MATCH (r:DosingRegimen)-[:REGIMEN_IN_VERSION]->(pv)
                    MATCH (r)-[:REGIMEN_FOR_ARM]->(a:Arm)
                    RETURN a.oid AS oid, a.name AS name, r.plannedDose AS plannedDose, r.doseUnit AS doseUnit ORDER BY oid""", Map.of("s", sid, "v", ver));
        return new Design(ver, eff, visits, dedupe(acts), arms);
    }

    private static List<Map<String, Object>> dedupe(List<Map<String, Object>> rows) {
        Map<Object, Map<String, Object>> m = new LinkedHashMap<>();
        for (var r : rows) m.putIfAbsent(r.get("oid"), r);
        return new ArrayList<>(m.values());
    }

    /** What is wrong with a delta against the protocol it amends, in words. Empty: it can be run. */
    static List<String> problems(Map<String, Object> delta, Design d, Access.Principal who, LocalDate asOf) {
        List<String> out = new ArrayList<>();
        String eff = str(delta.get("effectiveFrom"));
        LocalDate effDate = null;
        if (eff == null) out.add("Give an effective date.");
        else try { effDate = LocalDate.parse(eff); } catch (Exception e) { out.add("The effective date must be a date (YYYY-MM-DD)."); }
        if (effDate != null && d.effectiveFrom != null && !effDate.isAfter(LocalDate.parse(d.effectiveFrom.substring(0, 10))))
            out.add("The effective date must be after " + d.version + "'s (" + d.effectiveFrom.substring(0, 10) + ").");
        if (str(delta.get("newVersion")) == null) out.add("Give the draft a version ID.");
        else if (String.valueOf(delta.get("newVersion")).equals(d.version)) out.add(d.version + " exists already: give the draft a new version ID.");
        Map<String, Map<String, Object>> visits = new HashMap<>();
        for (var v : d.visits) visits.put(String.valueOf(v.get("oid")), v);
        Set<String> acts = new HashSet<>();
        for (var a : d.activities) acts.add(String.valueOf(a.get("oid")));
        Set<String> arms = new HashSet<>();
        for (var a : d.arms) arms.add(String.valueOf(a.get("oid")));
        List<?> changes = delta.get("changes") instanceof List<?> l ? l : List.of();
        if (changes.isEmpty()) out.add("Add at least one change.");
        int i = 0;
        for (Object o : changes) {
            i++;
            if (!(o instanceof Map<?, ?> c)) { out.add("Change " + i + " is not an object."); continue; }
            String type = str(c.get("type")), visit = str(c.get("visit")), act = str(c.get("activity"));
            String at = "Change " + i + (type == null ? "" : " (" + type + ")") + ": ";
            if (type == null || !TYPES.contains(type)) { out.add(at + "pick a type."); continue; }
            for (String f : List.of("day", "before", "after", "plannedDose"))
                if (c.get(f) != null && !(c.get(f) instanceof Number)) out.add(at + f + " must be a number.");
            for (String f : List.of("before", "after"))
                if (c.get(f) instanceof Number n && n.doubleValue() < 0) out.add(at + f + " can't be negative.");
            Map<String, Object> v = visit == null ? null : visits.get(visit);
            switch (type) {
                case "window" -> {
                    if (visit == null) out.add(at + "pick a visit.");
                    else if (v == null) out.add(at + visit + " is not a visit in " + d.version + ".");
                    else if (Boolean.TRUE.equals(v.get("anchor"))) out.add(at + visit + " is day 0: its window can't move.");
                    else if (v.get("day") == null) out.add(at + visit + " has no scheduled day (unscheduled visits have no window).");
                    if (c.get("day") == null && c.get("before") == null && c.get("after") == null) out.add(at + "give day, before or after.");
                }
                case "addActivity", "removeActivity" -> {
                    if (visit == null) out.add(at + "pick a visit.");
                    else if (v == null) out.add(at + visit + " is not a visit in " + d.version + ".");
                    if (act == null) out.add(at + "pick an activity.");
                    else if (type.equals("addActivity") && !acts.contains(act) && str(c.get("name")) == null)
                        out.add(at + act + " is not an activity of the study: pick one, or give a name to add a new one.");
                    else if (v != null && v.get("acts") instanceof List<?> va) {
                        if (type.equals("addActivity") && va.contains(act)) out.add(at + act + " is already done at " + visit + ".");
                        if (type.equals("removeActivity") && !va.contains(act)) out.add(at + act + " is not done at " + visit + ".");
                    }
                }
                case "addVisit" -> {
                    if (visit == null) out.add(at + "give the new visit an OID.");
                    else if (v != null) out.add(at + visit + " exists already; use a window change.");
                    if (c.get("day") == null) out.add(at + "give the new visit a day.");
                    if (c.get("activities") instanceof List<?> l2) for (Object a : l2)
                        if (!acts.contains(String.valueOf(a))) out.add(at + a + " is not an activity of the study.");
                }
                case "removeVisit" -> {
                    if (visit == null) out.add(at + "pick a visit.");
                    else if (v == null) out.add(at + visit + " is not a visit in " + d.version + ".");
                    else if (Boolean.TRUE.equals(v.get("anchor"))) out.add(at + visit + " is day 0 and can't be removed.");
                }
                case "dose" -> {
                    if (!who.unblinded()) out.add(at + "dose changes need an unblinded user.");
                    else if (str(c.get("arm")) == null) out.add(at + "pick an arm.");
                    else if (!arms.contains(String.valueOf(c.get("arm")))) out.add(at + c.get("arm") + " is not an arm of the study.");
                    if (c.get("plannedDose") == null) out.add(at + "give the planned dose.");
                }
                case "eligibility" -> {
                    if (str(c.get("criterion")) == null) out.add(at + "name the criterion.");
                    if (!"add".equals(c.get("action")) && !"remove".equals(c.get("action"))) out.add(at + "action must be add or remove.");
                }
                default -> { }
            }
        }
        return out;
    }

    /** One change in words (the same wording as loaders/amend.py's describe_change). */
    static String describe(Map<?, ?> c) {
        Object t = c.get("type");
        String v = String.valueOf(c.get("visit"));
        if ("window".equals(t)) {
            List<String> bits = new ArrayList<>();
            if (c.get("day") != null) bits.add("target day " + c.get("day"));
            if (c.get("before") != null || c.get("after") != null)
                bits.add("window -" + Objects.toString(c.get("before"), "?") + "/+" + Objects.toString(c.get("after"), "?") + " days");
            return v + ": " + String.join(", ", bits);
        }
        if ("addActivity".equals(t)) return v + ": add " + Objects.toString(c.get("name"), String.valueOf(c.get("activity")));
        if ("removeActivity".equals(t)) return v + ": remove " + c.get("activity");
        if ("addVisit".equals(t)) return "add visit " + Objects.toString(c.get("name"), v) + " on day " + c.get("day")
                + " (-" + Objects.toString(c.get("before"), "0") + "/+" + Objects.toString(c.get("after"), "0") + ")";
        if ("removeVisit".equals(t)) return "remove visit " + v;
        if ("dose".equals(t)) return c.get("arm") + ": planned dose " + c.get("plannedDose") + (c.get("doseUnit") == null ? "" : " " + c.get("doseUnit"));
        return "eligibility: " + c.get("action") + " " + c.get("criterion") + (c.get("text") == null ? "" : " (" + c.get("text") + ")");
    }

    // ------------------------------------------------------------------ the panel
    /** amendment_draft: the saved draft as editable rows, with Run what-if for admins. */
    @SuppressWarnings("unchecked")
    static Panel panel(Tenant t, Access.Principal who, Map<String, Object> a) {
        if (!WhatIf.ENABLED) return WhatIfViews.missing("Amendment What-If is turned off.");
        Map<String, Object> draft = load(t, str(a.get("study")), str(a.get("draft")));
        if (draft == null) return WhatIfViews.missing("No draft " + a.get("draft") + ".");
        String sid = String.valueOf(draft.get("study")), id = String.valueOf(draft.get("id"));
        Design d = design(t, sid, who);
        if (d == null) return WhatIfViews.missing("Study " + sid + " has no protocol version in the graph.");
        Map<String, Object> delta = (Map<String, Object>) draft.get("delta");
        boolean blindDose = !who.unblinded() && delta.get("changes") instanceof List<?> l
                && l.stream().anyMatch(c -> c instanceof Map<?, ?> m && "dose".equals(m.get("type")));
        if (blindDose) return WhatIfViews.missing("This draft changes a planned dose, which only unblinded users may see.");
        List<String> problems = problems(delta, d, who, t.asOf(sid));
        List<Map<String, Object>> runs = WhatIf.rows(draft.get("runs"));
        Builder b = new Builder(newSurfaceId("amendment_draft"));
        b.data.put("study", sid);
        String head = "Draft amendment · " + sid + " " + delta.get("newVersion") + " (amends " + d.version + ")";
        String src = str(delta.get("source"));
        b.basic("meta", "Text").put("variant", "caption").put("text",
                (src == null ? "" : "Drafted from: “" + src.replace("\n", " ") + "” · ") + "by " + draft.get("createdBy") + " · not run yet: check it, edit it, then run it."
                + (runs.isEmpty() ? "" : " Runs so far: " + runs.size() + "."));
        b.custom("editor", "DeltaEditor", o -> {
            o.set("delta", App.M.valueToTree(delta));
            ObjectNode des = o.putObject("design").put("version", d.version);
            if (d.effectiveFrom != null) des.put("effectiveFrom", d.effectiveFrom.substring(0, 10));
            des.set("visits", App.M.valueToTree(d.visits));
            des.set("activities", App.M.valueToTree(d.activities));
            des.set("arms", App.M.valueToTree(d.arms));
            o.set("problems", App.M.valueToTree(problems));
            o.put("canRun", WhatIf.mayRun(who));
            o.put("asOf", t.asOf(sid).toString());
            o.putObject("runAction").put("name", "run_whatif").put("study", sid).put("draft", id);
            if (!runs.isEmpty()) o.set("runs", App.M.valueToTree(runs));
        });
        b.root(b.heading(head), "meta", "editor");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("draft", id);
        result.put("study", sid);
        result.put("baseVersion", d.version);
        result.put("newVersion", delta.get("newVersion"));
        result.put("effectiveFrom", delta.get("effectiveFrom"));
        result.put("changes", (delta.get("changes") instanceof List<?> ch ? ch : List.of()).stream()
                .map(c -> c instanceof Map<?, ?> m ? describe(m) : String.valueOf(c)).toList());
        result.put("problems", problems);
        result.put("note", "Drafted, not run. The user checks and edits the rows in the panel and presses Run what-if (about 20 seconds). "
                + "Don't claim any impact numbers until a run exists." + (problems.isEmpty() ? "" : " Mention the problems so the user can fix them."));
        return new Panel(result, b.messages(), "Draft " + delta.get("newVersion") + " " + sid, "amendment_draft", Map.of("study", sid, "draft", id));
    }

    // ------------------------------------------------------------------ Run what-if (POST /api/ui/action run_whatif)
    /** Runs the edited delta of a draft and returns the impact panel. Errors are UserErrors with a status. */
    @SuppressWarnings("unchecked")
    static Panel runAction(Tenant t, Access.Principal who, String study, String draftId, String deltaJson) throws Exception {
        if (!WhatIf.mayRun(who)) throw new Imports.UserError(403, "Only an admin can run a what-if.");
        Map<String, Object> draft = load(t, study, draftId);
        if (draft == null) throw new Imports.UserError(404, "No draft " + draftId + ".");
        String sid = String.valueOf(draft.get("study"));
        Map<String, Object> delta;
        if (deltaJson == null) delta = (Map<String, Object>) draft.get("delta");
        else {
            if (deltaJson.length() > 100_000) throw new Imports.UserError(413, "That draft is too big.");
            try { delta = App.M.readValue(deltaJson, new TypeReference<LinkedHashMap<String, Object>>() { }); }
            catch (Exception e) { throw new Imports.UserError(400, "The edited draft isn't valid JSON."); }
            List<Map<String, Object>> changes = new ArrayList<>();
            if (delta.get("changes") instanceof List<?> l) for (Object o : l) if (o instanceof Map<?, ?> m) changes.add(clean((Map<String, Object>) m));
            delta.put("changes", changes);
        }
        Map<String, Object> saved = (Map<String, Object>) draft.get("delta");
        delta.put("format", "open-ct-delta/1");
        delta.put("studyId", sid);                      // a draft runs against its own study only
        if (saved.get("source") != null) delta.put("source", saved.get("source"));
        else delta.remove("source");
        Design d = design(t, sid, who);
        if (d == null) throw new Imports.UserError(409, "Study " + sid + " has no protocol version in the graph.");
        delta.put("baseVersion", d.version);
        List<String> problems = problems(delta, d, who, t.asOf(sid));
        if (!problems.isEmpty()) throw new Imports.UserError(422, "Fix the draft first: " + String.join(" ", problems));
        delta.keySet().retainAll(Set.of("format", "studyId", "baseVersion", "newVersion", "name", "effectiveFrom", "rationale", "source", "changes"));
        Map<String, Object> r = WhatIf.run(t, delta, who);
        // the draft keeps its latest edits and the runs made from it
        draft.put("delta", delta);
        List<Object> runs = new ArrayList<>(draft.get("runs") instanceof List<?> l ? l : List.of());
        runs.add(Map.of("whatif", r.get("id"), "ranAt", r.get("ranAt"), "ranBy", r.get("ranBy")));
        draft.put("runs", runs);
        draft.put("updatedAt", Instant.now().toString());
        save(t, draft);
        return WhatIfViews.impact(t, who, Map.of("study", sid, "whatif", r.get("id")));
    }

    // ------------------------------------------------------------------ saved drafts
    private static Path dir(Tenant t, String study) {
        if (study == null || !study.matches("[A-Za-z0-9._-]{1,80}")) throw new Imports.UserError(400, "Invalid study");
        return t.dir.resolve("whatifs").resolve(study).resolve("drafts");
    }

    static void save(Tenant t, Map<String, Object> draft) throws IOException {
        Path d = dir(t, String.valueOf(draft.get("study")));
        Files.createDirectories(d);
        Path f = d.resolve(draft.get("id") + ".json"), tmp = d.resolve(draft.get("id") + ".json.tmp");
        App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), draft);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static Map<String, Object> load(Tenant t, String study, String id) {
        if (!WhatIf.validId(id)) return null;
        for (String s : study != null ? List.of(study) : t.studyIds()) {
            Path f;
            try { f = dir(t, s).resolve(id + ".json"); } catch (Imports.UserError e) { continue; }
            if (!Files.exists(f)) continue;
            try { return App.M.readValue(f.toFile(), new TypeReference<LinkedHashMap<String, Object>>() { }); }
            catch (IOException e) { throw new IllegalStateException("Can't read " + f + ": " + e.getMessage(), e); }
        }
        return null;
    }
}
