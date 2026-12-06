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
 * Saved chats. Each chat belongs to one user in one tenant and is about one study (or "all" studies), like a
 * conversation inside a project. They are kept as JSON files in DATA_DIR/tenants/{tenant}/chats/{user}/{id}.json
 * (the default tenant: DATA_DIR/chats/...), so they survive restarts and go with the tenant.
 *
 * A chat remembers whether it was made with unblinded access. A user who is blinded now never sees a chat made
 * while they were unblinded, since its answers can name arms or doses.
 *
 * GET /api/chats?study=X            the user's chats about X (X = a study ID, or all), newest first
 * GET /api/chats/{id}               one chat with its messages
 * PATCH /api/chats/{id} {title}     rename
 * DELETE /api/chats/{id}            delete
 * The chat endpoint (/api/chat) appends each question and answer to the chat named by chatId, or starts one.
 */
final class Chats {
    private Chats() { }

    static final int MAX_MESSAGES = 400;

    static Path dir(Tenant t, Access.Principal p) {
        return t.dir.resolve("chats").resolve(userKey(p.user()));
    }

    /** A file-name-safe key for a user name: kept as is when it is plain, else hex. */
    static String userKey(String user) {
        String u = user == null ? "" : user.toLowerCase(Locale.ROOT);
        if (u.matches("[a-z0-9][a-z0-9._-]{0,63}") && !u.contains("..")) return u;
        return "x-" + HexFormat.of().formatHex(String.valueOf(user).getBytes(StandardCharsets.UTF_8));
    }

    static boolean validId(String id) { return id != null && id.matches("[a-z0-9]{10,40}"); }

    static String newId() {
        return Long.toString(System.currentTimeMillis(), 36) + Long.toString(Imports.RNG.nextLong() & Long.MAX_VALUE, 36).substring(0, 8);
    }

    /** The chat, if it is this user's and they may see it now; else null. */
    static ObjectNode get(Tenant t, Access.Principal p, String id) {
        if (!validId(id)) return null;
        Path f = dir(t, p).resolve(id + ".json");
        if (!Files.isRegularFile(f)) return null;
        try {
            ObjectNode c = (ObjectNode) App.M.readTree(f.toFile());
            return visible(c, p) ? c : null;
        } catch (IOException e) {
            App.log("can't read chat " + f + ": " + e.getMessage());
            return null;
        }
    }

    static boolean visible(JsonNode c, Access.Principal p) {
        return p.unblinded() || !c.path("unblinded").asBoolean(false);
    }

    /** A new, unsaved chat about a study (null = all studies). */
    static ObjectNode create(Access.Principal p, String study, String firstQuestion) {
        ObjectNode c = App.M.createObjectNode();
        c.put("id", newId());
        c.put("title", title(firstQuestion));
        c.put("study", study == null ? "all" : study);
        c.put("unblinded", p.unblinded());
        c.put("created", Instant.now().toString());
        c.putArray("messages");
        return c;
    }

    static String title(String q) {
        String s = q == null ? "" : q.replaceAll("\\s+", " ").trim();
        if (s.length() <= 60) return s.isEmpty() ? "New chat" : s;
        int cut = s.lastIndexOf(' ', 57);
        return s.substring(0, cut > 30 ? cut : 57) + "…";
    }

    static synchronized void save(Tenant t, Access.Principal p, ObjectNode c) throws IOException {
        ArrayNode m = (ArrayNode) c.get("messages");
        while (m.size() > MAX_MESSAGES) m.remove(0);
        c.put("updated", Instant.now().toString());
        Path d = dir(t, p);
        Files.createDirectories(d);
        Path tmp = d.resolve(c.get("id").asText() + ".json.tmp");
        App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), c);
        Files.move(tmp, d.resolve(c.get("id").asText() + ".json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static List<Map<String, Object>> list(Tenant t, Access.Principal p, String study) {
        List<Map<String, Object>> out = new ArrayList<>();
        Path d = dir(t, p);
        if (!Files.isDirectory(d)) return out;
        try (var files = Files.list(d)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                String n = f.getFileName().toString();
                if (!n.endsWith(".json")) continue;
                try {
                    JsonNode c = App.M.readTree(f.toFile());
                    if (!visible(c, p)) continue;
                    if (study != null && !study.equals(c.path("study").asText())) continue;
                    out.add(App.mapOf("id", c.path("id").asText(), "title", c.path("title").asText(), "study", c.path("study").asText(),
                            "updated", c.path("updated").asText(c.path("created").asText()), "messages", c.path("messages").size()));
                } catch (IOException e) { App.log("can't read chat " + f + ": " + e.getMessage()); }
            }
        } catch (IOException e) { App.log("can't list chats in " + d + ": " + e.getMessage()); }
        out.sort((a, b) -> String.valueOf(b.get("updated")).compareTo(String.valueOf(a.get("updated"))));
        return out;
    }

    static void handle(HttpExchange ex) throws IOException {
        Access.Principal p = App.principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        String method = ex.getRequestMethod();
        String[] parts = ex.getRequestURI().getPath().replaceAll("/+$", "").split("/");   // "", api, chats, {id}
        String id = parts.length > 3 ? parts[3] : null;
        try {
            if (id == null) {
                if (!method.equals("GET")) { App.json(ex, 405, Map.of("error", "Use GET")); return; }
                String s = App.param(ex, "study");
                App.json(ex, 200, Map.of("chats", list(t, p, s == null || s.isBlank() ? null : s)));
                return;
            }
            ObjectNode c = get(t, p, id);
            if (c == null) { App.json(ex, 404, Map.of("error", "No such chat")); return; }
            switch (method) {
                case "GET" -> App.json(ex, 200, c);
                case "PATCH" -> {
                    String title = App.M.readTree(ex.getRequestBody()).path("title").asText("").replaceAll("\\s+", " ").trim();
                    if (title.isEmpty()) { App.json(ex, 400, Map.of("error", "Give the chat a title")); return; }
                    c.put("title", title.length() > 120 ? title.substring(0, 120) : title);
                    save(t, p, c);
                    App.json(ex, 200, Map.of("ok", true, "title", c.get("title").asText()));
                }
                case "DELETE" -> {
                    Files.deleteIfExists(dir(t, p).resolve(id + ".json"));
                    App.json(ex, 200, Map.of("ok", true));
                }
                default -> App.json(ex, 405, Map.of("error", "Use GET, PATCH or DELETE"));
            }
        } catch (IOException e) {
            App.log("chats: " + e.getMessage());
            App.json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }
}
