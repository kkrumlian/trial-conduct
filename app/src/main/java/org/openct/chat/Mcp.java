package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.util.*;

/**
 * The remote MCP server: POST /mcp speaks the MCP Streamable HTTP transport, so Claude and ChatGPT custom connectors
 * (and Claude Code, MCP Inspector, ...) can use the same 15 read-only tools as the chat page.
 * <p>
 * The server is stateless: it doesn't issue Mcp-Session-Id and answers every request with a single JSON response
 * (the transport allows JSON instead of an SSE stream). It has no server-to-client messages, so GET (the optional
 * SSE stream) returns 405. Every request carries its own bearer token, which decides blinded or unblinded access.
 * <p>
 * Authentication, checked in this order:
 * <ol>
 *   <li>a static bearer token: MCP_TOKEN (blinded) or MCP_TOKEN_UNBLINDED (unblinded), for Claude Code, the API and scripts</li>
 *   <li>an OAuth access token from /oauth/token (see {@link OAuth}), for Claude and ChatGPT connectors</li>
 *   <li>nothing, only if MCP_ALLOW_ANONYMOUS=true (blinded)</li>
 * </ol>
 */
final class Mcp {
    private Mcp() { }

    static final ObjectMapper M = new ObjectMapper();
    static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");  // newest first
    static final String TOKEN = App.env("MCP_TOKEN", ""), TOKEN_UNBLINDED = App.env("MCP_TOKEN_UNBLINDED", "");
    static final boolean ANONYMOUS = Boolean.parseBoolean(App.env("MCP_ALLOW_ANONYMOUS", "false"));
    static final String DEFAULT_STUDY = App.env("CT_STUDY", "");
    static final List<String> ALLOWED_ORIGINS = Arrays.stream(App.env("MCP_ALLOWED_ORIGINS", "").split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).toList();
    static final String VERSION = Optional.ofNullable(Mcp.class.getPackage().getImplementationVersion()).orElse("0.1.0");

    static boolean anyAuth() { return !TOKEN.isBlank() || !TOKEN_UNBLINDED.isBlank() || OAuth.enabled(); }

    static String describeAuth() {
        List<String> a = new ArrayList<>();
        if (OAuth.enabled()) a.add("OAuth (" + Access.USERS.size() + " users)");
        if (!TOKEN.isBlank()) a.add("MCP_TOKEN (blinded)");
        if (!TOKEN_UNBLINDED.isBlank()) a.add("MCP_TOKEN_UNBLINDED");
        if (ANONYMOUS) a.add("anonymous (blinded)");
        return a.isEmpty() ? "none configured, so /mcp refuses every request" : String.join(", ", a);
    }

    // ------------------------------------------------------------------ HTTP
    static void handle(HttpExchange ex) throws IOException {
        try {
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null && !originAllowed(ex, origin)) {  // DNS-rebinding protection, as the transport spec requires
                App.json(ex, 403, Map.of("error", "Origin not allowed: " + origin + " (see MCP_ALLOWED_ORIGINS)"));
                return;
            }
            if (origin != null) cors(ex, origin);
            switch (ex.getRequestMethod()) {
                case "OPTIONS" -> { ex.sendResponseHeaders(204, -1); ex.close(); return; }
                case "POST" -> { }
                default -> {  // GET (server-to-client stream) and DELETE (end session) aren't offered by a stateless server
                    ex.getResponseHeaders().set("Allow", "POST, OPTIONS");
                    ex.sendResponseHeaders(405, -1);
                    ex.close();
                    return;
                }
            }
            Access.Principal p = authenticate(ex);
            if (p == null) {
                ex.getResponseHeaders().set("WWW-Authenticate", OAuth.enabled()
                        ? "Bearer resource_metadata=\"" + OAuth.resourceMetadataUrl(ex) + "\", scope=\"" + OAuth.SCOPE_READ + "\""
                        : "Bearer realm=\"Trial Conduct\"");
                App.json(ex, 401, Map.of("error", anyAuth() || ANONYMOUS ? "Sign in required" : "The MCP endpoint has no authentication configured; set MCP_TOKEN or APP_PASSWORD"));
                return;
            }
            JsonNode body;
            try { body = M.readTree(ex.getRequestBody()); } catch (Exception e) { send(ex, 400, error(null, -32700, "Parse error")); return; }
            String study = study(ex);
            if (body != null && body.isArray()) {  // JSON-RPC batch (2025-03-26)
                ArrayNode out = M.createArrayNode();
                for (JsonNode m : body) { JsonNode r = message(m, p, study); if (r != null) out.add(r); }
                if (out.isEmpty()) accepted(ex); else send(ex, 200, out);
            } else {
                JsonNode r = message(body, p, study);
                if (r == null) accepted(ex); else send(ex, 200, r);
            }
        } catch (Exception e) {
            App.log("mcp error: " + e);
            try { send(ex, 500, error(null, -32603, "Internal error")); } catch (Exception ignored) { }
        }
    }

    static Access.Principal authenticate(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String t = h.substring(7).trim();
            if (!TOKEN_UNBLINDED.isBlank() && Access.eq(t, TOKEN_UNBLINDED)) return new Access.Principal("token:unblinded", true, "token");
            if (!TOKEN.isBlank() && Access.eq(t, TOKEN)) return new Access.Principal("token:blinded", false, "token");
            if (OAuth.enabled()) return OAuth.principal(t);
            return null;
        }
        return ANONYMOUS ? new Access.Principal("anonymous", false, "open") : null;
    }

    /** Requests from a browser must come from this server's own origin, localhost, or MCP_ALLOWED_ORIGINS. */
    static boolean originAllowed(HttpExchange ex, String origin) {
        if (ALLOWED_ORIGINS.contains("*") || ALLOWED_ORIGINS.contains(origin)) return true;
        try {
            URI o = URI.create(origin);
            String host = Optional.ofNullable(o.getHost()).orElse("");
            if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]")) return true;
            return origin.equalsIgnoreCase(OAuth.base(ex));
        } catch (Exception e) {
            return false;
        }
    }

    static void cors(HttpExchange ex, String origin) {
        var h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", origin);
        h.set("Vary", "Origin");
        h.set("Access-Control-Allow-Methods", "POST, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, Mcp-Session-Id, Mcp-Protocol-Version, Last-Event-ID");
        h.set("Access-Control-Expose-Headers", "WWW-Authenticate, Mcp-Session-Id");
        h.set("Access-Control-Max-Age", "600");
    }

    /** The study tools use when none is named: ?study= on the connector URL, else CT_STUDY, else none. */
    static String study(HttpExchange ex) {
        String s = App.param(ex, "study");
        if (s != null && !s.equalsIgnoreCase("all")) return s;
        return DEFAULT_STUDY.isBlank() ? null : DEFAULT_STUDY;
    }

    static void accepted(HttpExchange ex) throws IOException {
        ex.sendResponseHeaders(202, -1);
        ex.close();
    }

    static void send(HttpExchange ex, int code, JsonNode body) throws IOException {
        byte[] b = M.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(b); }
    }

    // ------------------------------------------------------------------ JSON-RPC
    /** The response to one message, or null for a notification or a response (nothing to send back). */
    static JsonNode message(JsonNode m, Access.Principal p, String study) {
        if (m == null || !m.isObject() || !"2.0".equals(m.path("jsonrpc").asText())) return error(null, -32600, "Invalid Request");
        if (!m.has("method")) return null;              // a response from the client; we never ask it anything
        JsonNode id = m.get("id");
        if (id == null || id.isNull()) return null;    // notification (initialized, cancelled, ...)
        JsonNode params = m.path("params");
        String method = m.path("method").asText();
        try {
            return switch (method) {
                case "initialize" -> result(id, initialize(params, p, study));
                case "ping" -> result(id, M.createObjectNode());
                case "tools/list" -> result(id, toolsList(p, study));
                case "tools/call" -> toolsCall(id, params, p, study);
                default -> error(id, -32601, "Method not found: " + method);
            };
        } catch (Exception e) {
            App.log("mcp " + method + " failed: " + e);
            return error(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    static ObjectNode initialize(JsonNode params, Access.Principal p, String study) {
        String asked = params.path("protocolVersion").asText("");
        ObjectNode r = M.createObjectNode().put("protocolVersion", VERSIONS.contains(asked) ? asked : VERSIONS.get(0));
        r.putObject("capabilities").putObject("tools").put("listChanged", false);
        r.putObject("serverInfo").put("name", "trial-conduct-mcp").put("title", "Trial Conduct").put("version", VERSION);
        r.put("instructions", instructions(p, study));
        App.log("mcp: " + p.user() + " (" + p.role() + ", " + p.via() + ") connected: "
                + params.path("clientInfo").path("name").asText("?") + " " + params.path("clientInfo").path("version").asText("") + ", protocol " + r.get("protocolVersion").asText());
        return r;
    }

    static String instructions(Access.Principal p, String study) {
        String s = Tools.INSTRUCTIONS + "\n- Today is " + App.today() + "; demo studies (synthetic data) are evaluated as of " + App.DEMO_AS_OF + ".";
        if (study != null) s += "\n- This connection's study is " + study + ": tools that take a `study` use it when you leave it out; pass another study ID to look elsewhere.";
        if (!p.unblinded()) s += "\n" + Access.BLINDED_NOTE;
        return s;
    }

    static ObjectNode toolsList(Access.Principal p, String study) {
        if (!Tenant.of(p).ready()) throw new IllegalStateException("not ready yet; try again in a moment");
        ObjectNode r = M.createObjectNode();
        ArrayNode list = r.putArray("tools");
        for (JsonNode d : Access.definitions(Tenant.of(p).tools, p.unblinded())) {
            JsonNode fn = d.path("function");
            ObjectNode t = list.addObject().put("name", fn.path("name").asText());
            t.put("title", title(fn.path("name").asText()));
            t.put("description", fn.path("description").asText());
            ObjectNode schema = fn.path("parameters").deepCopy();
            if (study != null && schema.path("properties").has("study"))
                ((ObjectNode) schema.path("properties").path("study")).put("description", "Study ID; omit for this connection's study, " + study);
            t.set("inputSchema", schema);
            t.putObject("annotations").put("title", title(fn.path("name").asText())).put("readOnlyHint", true).put("destructiveHint", false)
                    .put("idempotentHint", true).put("openWorldHint", false);
        }
        return r;
    }

    static String title(String name) {
        String s = name.replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    @SuppressWarnings("unchecked")
    static JsonNode toolsCall(JsonNode id, JsonNode params, Access.Principal p, String study) throws IOException {
        String name = params.path("name").asText("");
        Tenant tenant = Tenant.of(p);
        if (!tenant.ready()) return error(id, -32603, "Not ready: " + tenant.status.get("phase") + " " + tenant.status.get("detail"));
        boolean known = false, scoped = false;
        for (JsonNode d : tenant.tools.definitions())
            if (d.path("function").path("name").asText().equals(name)) {
                known = true;
                scoped = d.path("function").path("parameters").path("properties").has("study");
            }
        if (!known) return error(id, -32602, "Unknown tool: " + name);
        Map<String, Object> args = params.path("arguments").isObject() ? M.convertValue(params.get("arguments"), Map.class) : new HashMap<>();
        if (study != null && scoped && (args.get("study") == null || String.valueOf(args.get("study")).isBlank())) args.put("study", study);
        long t0 = System.nanoTime();
        Map<String, Object> result = Access.call(tenant.toolsFor(args), name, args, p);
        String text = M.writeValueAsString(result);
        boolean isError = result.containsKey("error");
        App.log("mcp: " + p.user() + " (" + p.role() + ") " + name + " " + M.writeValueAsString(args) + " -> " + text.length() + " chars"
                + (isError ? " ERROR " + result.get("error") : "") + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        ObjectNode r = M.createObjectNode();
        r.putArray("content").addObject().put("type", "text").put("text", text);
        r.put("isError", isError);
        return result(id, r);
    }

    static ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode r = M.createObjectNode().put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("result", result);
        return r;
    }

    static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode r = M.createObjectNode().put("jsonrpc", "2.0");
        r.set("id", id == null ? M.nullNode() : id);
        r.putObject("error").put("code", code).put("message", message);
        return r;
    }
}
