package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;

/**
 * What a user keeps in a study besides chats: the panels pinned to the study's Home tab, and the ticks on monitoring
 * visit prep checklists. Both are per user, tenant and study, kept as JSON under the tenant's directory:
 * pins/{user}/{study}.json and prep/{user}/{study}/{site}.json.
 * <p>
 * A pin stores the query behind a panel (a view and its arguments), never its data. Opening the Home tab runs each
 * pin again as the signed-in user, so it is live and blinding applies to whoever looks at it now.
 *
 * <pre>
 * GET    /api/pins?study=X                 the user's pins in study X (X = a study ID or all), in order
 * POST   /api/pins {study, title, query}   pin a panel's query {view, args}
 * POST   /api/pins/order {study, ids}      reorder
 * DELETE /api/pins/{id}?study=X            unpin
 * GET    /api/pins/{id}/panel?study=X      run the pin now and return its panel
 * GET    /api/prep?study=X&amp;site=S          ticked items of the site's visit prep checklist
 * POST   /api/prep {study, site, item, done}  tick or untick one item
 * </pre>
 */
final class Workspace {
    private Workspace() { }

    static final int MAX_PINS = 30;
    static final int MAX_TICKS = 2000;

    /** A file-name-safe key for a study or site ID: kept as is when it is plain, else hex. */
    static String key(String s) {
        String v = s == null || s.isBlank() ? "all" : s;
        if (v.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}") && !v.contains("..")) return v;
        return "x-" + HexFormat.of().formatHex(v.getBytes(StandardCharsets.UTF_8));
    }

    static Path pinsFile(Tenant t, Access.Principal p, String study) {
        return t.dir.resolve("pins").resolve(Chats.userKey(p.user())).resolve(key(study) + ".json");
    }

    static Path prepFile(Tenant t, Access.Principal p, String study, String site) {
        return t.dir.resolve("prep").resolve(Chats.userKey(p.user())).resolve(key(study)).resolve(key(site) + ".json");
    }

    static ObjectNode read(Path f) {
        if (!Files.isRegularFile(f)) return App.M.createObjectNode();
        try {
            JsonNode n = App.M.readTree(f.toFile());
            return n instanceof ObjectNode o ? o : App.M.createObjectNode();
        } catch (IOException e) {
            App.log("can't read " + f + ": " + e.getMessage());
            return App.M.createObjectNode();
        }
    }

    static void write(Path f, ObjectNode o) throws IOException {
        Files.createDirectories(f.getParent());
        o.put("updated", Instant.now().toString());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), o);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ------------------------------------------------------------------ visit prep ticks
    /** The ticked items of a site's checklist: {itemId: {at}}. */
    static synchronized ObjectNode prepState(Tenant t, Access.Principal p, String study, String site) {
        JsonNode d = read(prepFile(t, p, study, site)).path("done");
        return d instanceof ObjectNode o ? o : App.M.createObjectNode();
    }

    static synchronized ObjectNode tick(Tenant t, Access.Principal p, String study, String site, String item, boolean done) throws IOException {
        Path f = prepFile(t, p, study, site);
        ObjectNode o = read(f);
        o.put("study", study).put("site", site);
        ObjectNode d = o.path("done") instanceof ObjectNode x ? x : o.putObject("done");
        if (done) { if (d.size() < MAX_TICKS) d.putObject(item).put("at", Instant.now().toString()); }
        else d.remove(item);
        write(f, o);
        return d;
    }

    // ------------------------------------------------------------------ pins
    static synchronized ArrayNode pins(Tenant t, Access.Principal p, String study) {
        JsonNode a = read(pinsFile(t, p, study)).path("pins");
        return a instanceof ArrayNode x ? x : App.M.createArrayNode();
    }

    static synchronized void savePins(Tenant t, Access.Principal p, String study, ArrayNode pins) throws IOException {
        ObjectNode o = App.M.createObjectNode().put("study", study == null ? "all" : study);
        o.set("pins", pins);
        write(pinsFile(t, p, study), o);
    }

    static JsonNode find(ArrayNode pins, String id) {
        for (JsonNode x : pins) if (x.path("id").asText().equals(id)) return x;
        return null;
    }

    static void handlePins(HttpExchange ex) throws IOException {
        Access.Principal who = App.principal(ex);
        if (who == null) return;
        Tenant t = Tenant.of(who);
        String method = ex.getRequestMethod();
        String[] parts = ex.getRequestURI().getPath().replaceAll("/+$", "").split("/");   // "", api, pins, {id}, panel
        String id = parts.length > 3 ? parts[3] : null;
        try {
            if (id == null) {
                if (method.equals("GET")) { App.json(ex, 200, Map.of("pins", pins(t, who, studyParam(ex)))); return; }
                if (!method.equals("POST")) { App.json(ex, 405, Map.of("error", "Use GET or POST")); return; }
                JsonNode body = App.M.readTree(ex.getRequestBody());
                String study = studyOf(body);
                String view = body.path("query").path("view").asText("");
                if (!Views.VIEWS.containsKey(view)) { App.json(ex, 400, Map.of("error", "Can't pin view '" + view + "'")); return; }
                Map<String, Object> args = Views.cleanArgs(App.M.convertValue(body.path("query").path("args"), Map.class));
                String title = body.path("title").asText(view).replaceAll("\\s+", " ").trim();
                if (title.length() > 120) title = title.substring(0, 120);
                synchronized (Workspace.class) {
                    ArrayNode pins = pins(t, who, study);
                    if (pins.size() >= MAX_PINS) { App.json(ex, 400, Map.of("error", "Home holds up to " + MAX_PINS + " pins. Remove one first.")); return; }
                    for (JsonNode x : pins)
                        if (x.path("view").asText().equals(view) && App.M.valueToTree(args).equals(x.path("args"))) {
                            App.json(ex, 200, Map.of("pin", x, "already", true)); return;
                        }
                    ObjectNode pin = pins.addObject().put("id", Chats.newId()).put("title", title).put("view", view);
                    pin.set("args", App.M.valueToTree(args));
                    pin.put("created", Instant.now().toString());
                    savePins(t, who, study, pins);
                    App.log("pin " + view + " " + args + " by " + who.user() + " in " + study);
                    App.json(ex, 200, Map.of("pin", pin));
                }
                return;
            }
            if (id.equals("order")) {
                if (!method.equals("POST")) { App.json(ex, 405, Map.of("error", "Use POST")); return; }
                JsonNode body = App.M.readTree(ex.getRequestBody());
                String study = studyOf(body);
                synchronized (Workspace.class) {
                    ArrayNode pins = pins(t, who, study), out = App.M.createArrayNode();
                    Set<String> seen = new HashSet<>();
                    for (JsonNode x : body.path("ids")) {
                        JsonNode pin = find(pins, x.asText());
                        if (pin != null && seen.add(x.asText())) out.add(pin);
                    }
                    for (JsonNode pin : pins) if (seen.add(pin.path("id").asText())) out.add(pin);
                    savePins(t, who, study, out);
                    App.json(ex, 200, Map.of("pins", out));
                }
                return;
            }
            String study = studyParam(ex);
            if (parts.length > 4 && parts[4].equals("panel")) {
                if (!method.equals("GET")) { App.json(ex, 405, Map.of("error", "Use GET")); return; }
                JsonNode pin = find(pins(t, who, study), id);
                if (pin == null) { App.json(ex, 404, Map.of("error", "No such pin")); return; }
                if (!t.ready()) { App.json(ex, 503, Map.of("error", "not ready")); return; }
                Views.Panel panel = Views.render(t, who, pin.path("view").asText(), App.M.convertValue(pin.path("args"), Map.class));
                if (!panel.ok()) { App.json(ex, 422, Map.of("error", String.valueOf(panel.result().get("error")))); return; }
                App.json(ex, 200, Map.of("panel", Views.panelJson(panel)));
                return;
            }
            if (!method.equals("DELETE")) { App.json(ex, 405, Map.of("error", "Use DELETE")); return; }
            synchronized (Workspace.class) {
                ArrayNode pins = pins(t, who, study), out = App.M.createArrayNode();
                for (JsonNode x : pins) if (!x.path("id").asText().equals(id)) out.add(x);
                if (out.size() == pins.size()) { App.json(ex, 404, Map.of("error", "No such pin")); return; }
                savePins(t, who, study, out);
                App.json(ex, 200, Map.of("ok", true));
            }
        } catch (IOException | IllegalArgumentException e) {
            App.log("pins: " + e.getMessage());
            App.json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    static void handlePrep(HttpExchange ex) throws IOException {
        Access.Principal who = App.principal(ex);
        if (who == null) return;
        Tenant t = Tenant.of(who);
        try {
            switch (ex.getRequestMethod()) {
                case "GET" -> {
                    String site = App.param(ex, "site");
                    if (site == null || site.isBlank()) { App.json(ex, 400, Map.of("error", "Give a site")); return; }
                    App.json(ex, 200, Map.of("done", prepState(t, who, studyParam(ex), site)));
                }
                case "POST" -> {
                    JsonNode body = App.M.readTree(ex.getRequestBody());
                    String site = body.path("site").asText(""), item = body.path("item").asText("");
                    String study = body.path("study").asText("");
                    if (site.isBlank() || study.isBlank() || item.isBlank() || item.length() > 300) { App.json(ex, 400, Map.of("error", "Give study, site and item")); return; }
                    App.json(ex, 200, Map.of("done", tick(t, who, study, site, item, body.path("done").asBoolean())));
                }
                default -> App.json(ex, 405, Map.of("error", "Use GET or POST"));
            }
        } catch (IOException e) {
            App.log("prep: " + e.getMessage());
            App.json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    static String studyParam(HttpExchange ex) {
        String s = App.param(ex, "study");
        return s == null || s.isBlank() ? "all" : s;
    }

    static String studyOf(JsonNode body) {
        String s = body.path("study").asText("");
        return s.isBlank() ? "all" : s;
    }
}
