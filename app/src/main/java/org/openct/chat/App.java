package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * Trial Conduct chat: one Java process with an embedded ArcadeDB graph database (or a remote ArcadeDB server, GRAPH_MODE=remote),
 * the study data loaded on first start, a chat web page,
 * and an OpenAI model that answers by calling the read-only tools in {@link Tools}.
 */
public final class App {
    static final ObjectMapper M = new ObjectMapper();
    static final Map<String, String> ENV = System.getenv();

    static String env(String k, String dflt) {
        String v = ENV.get(k);
        return v == null || v.isBlank() ? dflt : v;
    }

    // configuration (environment variables)
    static final int PORT = Integer.parseInt(env("PORT", "3000"));
    static final Path DATA_DIR = Path.of(env("DATA_DIR", "./data"));        // the graph (DATA_DIR/graph), OAuth key, users file
    static final String BUNDLE = env("BUNDLE", "");                 // a .json.gz bundle on disk; default: the one inside the jar
    static final String LOAD_ON_START = env("LOAD_ON_START", "auto").toLowerCase(); // auto | always | never
    // where the graph lives: embedded (ArcadeDB inside this JVM, in DATA_DIR/graph) or remote (an ArcadeDB server over Bolt)
    static final String GRAPH_MODE = env("GRAPH_MODE", "embedded").toLowerCase();
    static final String ARCADEDB_URI = env("ARCADEDB_URI", "bolt://localhost:7687");    // same names as core/graphdb.py
    static final String ARCADEDB_USER = env("ARCADEDB_USER", "root");
    static final String ARCADEDB_PASSWORD = env("ARCADEDB_PASSWORD", "");
    static final String ARCADEDB_DATABASE = env("ARCADEDB_DATABASE", "trialconduct");
    static final boolean ARCADEDB_ALLOW_WIPE = Boolean.parseBoolean(env("ARCADEDB_ALLOW_WIPE", "false")); // remote: lets LOAD_ON_START=always wipe
    static final String OPENAI_KEY = env("OPENAI_API_KEY", "");
    static final String OPENAI_BASE = env("OPENAI_BASE_URL", "https://api.openai.com/v1").replaceAll("/+$", "");
    static final String MODEL = env("OPENAI_MODEL", "gpt-6.2-sol");
    // "responses" (default) calls /v1/responses, which newer models need for function tools; "chat" keeps /v1/chat/completions
    // for OpenAI-compatible gateways that only offer that
    static final String OPENAI_API = env("OPENAI_API", "responses");
    static final String REASONING_EFFORT = env("OPENAI_REASONING_EFFORT", "low");   // reasoning models only; blank to leave it out
    // dates: live studies are evaluated as of today in CT_TIMEZONE; demo studies (synthetic data) as of the fixed CT_AS_OF
    static final LocalDate DEMO_AS_OF = LocalDate.parse(env("CT_AS_OF", "2026-11-27"));
    static final ZoneId ZONE = env("CT_TIMEZONE", "").isBlank() ? ZoneId.systemDefault() : ZoneId.of(env("CT_TIMEZONE", ""));
    private static final String FIXED_TODAY = env("CT_TODAY", "");   // tests only: pretend today is this date for live studies

    /** Today in the install's time zone (CT_TODAY overrides it, for tests). */
    static LocalDate today() { return FIXED_TODAY.isBlank() ? LocalDate.now(ZONE) : LocalDate.parse(FIXED_TODAY); }
    static final boolean CHAT = !OPENAI_KEY.isBlank();                 // the chat page needs an OpenAI key; MCP doesn't
    static final boolean MCP = Boolean.parseBoolean(env("MCP_ENABLED", "true"));
    static final int MAX_ROUNDS = Integer.parseInt(env("MAX_TOOL_ROUNDS", "8"));
    static final int MAX_TOOL_CHARS = Integer.parseInt(env("MAX_TOOL_CHARS", "60000"));
    static final boolean UI = Boolean.parseBoolean(env("A2UI_ENABLED", "true"));   // the show_view tool: answers as A2UI panels

    /** App-wide facts for /api/health; each tenant's own phase, detail and subject count are added per request. */
    static final Map<String, Object> status = Collections.synchronizedMap(new LinkedHashMap<>());
    static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    static void log(String s) { System.out.println(Instant.now() + " " + s); }

    public static void main(String[] args) throws Exception {
        status.put("tools", List.of());
        status.put("model", MODEL);
        status.put("asOf", Map.of("live", "today (" + ZONE + ")", "demo", DEMO_AS_OF.toString()));
        status.put("chat", CHAT);
        status.put("mcp", MCP);
        status.put("tenants", Tenant.ALL.size());
        if (!CHAT) { status.put("model", "chat off (no OPENAI_API_KEY)"); log("OPENAI_API_KEY is not set: the chat page is off; the graph, ODM files and /mcp still work"); }
        if (!Access.signInRequired()) log("WARNING: no APP_PASSWORD or APP_USERS_FILE; anyone who can reach the port can use the app" + (CHAT ? " and your OpenAI key" : ""));
        Files.createDirectories(DATA_DIR);
        OAuth.init(DATA_DIR);
        if (MCP) log("MCP endpoint at /mcp; authentication: " + Mcp.describeAuth() + (Mcp.DEFAULT_STUDY.isBlank() ? "" : "; default study " + Mcp.DEFAULT_STUDY));
        log("tenants: " + String.join(", ", Tenant.ALL.keySet()) + "; users: " + Access.USERS.size());

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(32));   // /api/ready?wait holds a thread per waiting visitor
        server.createContext("/api/health", App::health);
        server.createContext("/api/ready", Demo::ready);
        server.createContext("/api/login-options", ex -> json(ex, 200, mapOf("demoOpen", Demo.OPEN)));
        server.createContext("/api/login", App::login);
        server.createContext("/api/logout", App::logout);
        server.createContext("/api/me", ex -> {
            Access.Principal p = principal(ex);
            if (p == null) return;
            Tenant t = Tenant.of(p);
            json(ex, 200, mapOf("user", p.user(), "signInRequired", Access.signInRequired(), "access", p.role(), "chat", CHAT,
                    "admin", p.admin(), "tenant", t.id, "tenantName", t.name,
                    "whatif", UI && WhatIfDraft.offered(p), "demo", Demo.isDemoUser(p)));   // may draft amendments in chat: the What-If topic
        });
        server.createContext("/api/chat", App::chat);
        server.createContext("/api/sources", App::sources);
        server.createContext("/api/graph", ex -> {
            Access.Principal p = principal(ex);
            if (p == null) return;
            Tenant t = Tenant.of(p);
            if (!t.ready() || t.graph == null) { json(ex, 503, Map.of("error", "not ready")); return; }
            try {
                Map<String, Object> g = t.graph.subject(param(ex, "subject"), param(ex, "study"));
                json(ex, 200, p.unblinded() ? g : Access.redactGraph(g));
            } catch (Exception e) { json(ex, 500, Map.of("error", String.valueOf(e.getMessage()))); }
        });
        server.createContext("/api/studies", App::studies);
        server.createContext("/api/imports", Imports::handle);
        server.createContext("/api/chats", Chats::handle);
        server.createContext("/api/ui/action", Views::action);
        server.createContext("/api/pins", Workspace::handlePins);
        server.createContext("/api/prep", Workspace::handlePrep);
        server.createContext("/api/findings", Findings::handle);
        server.createContext("/api/whatif", WhatIf::handle);
        server.createContext("/api/subjects", ex -> {
            Access.Principal p = principal(ex);
            if (p == null) return;
            Tenant t = Tenant.of(p);
            if (!t.ready()) { json(ex, 503, Map.of("error", "not ready")); return; }
            String study = param(ex, "study");
            json(ex, 200, Map.of("study", study == null ? "" : study, "subjects", t.db.read("""
                    MATCH (s:StudySubject) WHERE $sid IS NULL OR s.studyId = $sid
                    RETURN s.subjectKey AS subject, s.studyId AS study ORDER BY study, subject""", mapOf("sid", study))));
        });
        server.createContext("/", App::staticFile);
        if (MCP) {
            server.createContext("/mcp", Mcp::handle);
            server.createContext("/.well-known/oauth-protected-resource", OAuth::protectedResource);
            server.createContext("/.well-known/oauth-authorization-server", OAuth::authorizationServer);
            server.createContext("/oauth/register", OAuth::register);
            server.createContext("/oauth/authorize", OAuth::authorize);
            server.createContext("/oauth/token", OAuth::token);
        }
        if (Boolean.parseBoolean(env("ENABLE_TOOL_ENDPOINT", "false"))) {
            // debugging/testing only: POST {"name": tool, "args": {...}} runs one tool without the model
            server.createContext("/api/tool-test", ex -> {
                Access.Principal p = principal(ex);
                if (p == null) return;
                Tenant t = Tenant.of(p);
                if (!t.ready()) { json(ex, 503, Map.of("error", "not ready")); return; }
                JsonNode b = M.readTree(ex.getRequestBody());
                Map<String, Object> targs = M.convertValue(b.path("args"), Map.class);
                json(ex, 200, Access.call(t.toolsFor(targs), b.path("name").asText(), targs, p));
            });
            log("tool test endpoint enabled at /api/tool-test");
        }
        server.start();
        log("Trial Conduct chat listening on :" + PORT + " (model " + MODEL + "; live studies as of today " + today() + " " + ZONE + ", demo studies as of " + DEMO_AS_OF + ")");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.stop(0); Tenant.ALL.values().forEach(Tenant::close); }));

        checkSettings();
        for (Tenant t : Tenant.ALL.values()) {
            try {
                t.start();
                List<String> names = new ArrayList<>();
                t.tools.definitions().forEach(d -> names.add(d.get("function").get("name").asText()));
                status.put("tools", names);
            } catch (Exception e) {
                t.status.put("phase", "error");
                t.status.put("detail", String.valueOf(e.getMessage()));
                log("tenant " + t.id + ": startup failed: " + e);
                e.printStackTrace();
            }
        }
        Findings.startDaily();
        Tenant d = Tenant.defaultTenant();
        log("ready: " + d.status.get("subjects") + " subjects in the default tenant, tools " + status.get("tools"));
    }

    static void checkSettings() {
        if (!List.of("auto", "always", "never").contains(LOAD_ON_START))
            throw new IllegalArgumentException("LOAD_ON_START must be auto, always or never, not '" + LOAD_ON_START + "'");
        if (!List.of("embedded", "remote").contains(GRAPH_MODE))
            throw new IllegalArgumentException("GRAPH_MODE must be embedded or remote, not '" + GRAPH_MODE + "'");
        if (GRAPH_MODE.equals("remote") && ARCADEDB_PASSWORD.isBlank()) throw new IllegalArgumentException("GRAPH_MODE=remote needs ARCADEDB_PASSWORD");
    }

    /** GET /api/health: open to all; the caller's tenant when they are signed in, else the default tenant. */
    static void health(HttpExchange ex) throws IOException {
        Access.Principal p = Access.signInRequired() ? peek(ex) : principal(ex);
        Tenant t = p == null ? Tenant.defaultTenant() : Tenant.of(p);
        Map<String, Object> out = new LinkedHashMap<>(status);
        if (Demo.DAILY_LIMIT > 0 || Demo.DAILY_LIMIT_PER_IP > 0) out.put("chatToday", Demo.usage());
        synchronized (t.status) { out.putAll(t.status); }
        json(ex, 200, out);
    }

    // ------------------------------------------------------------------ sign-in (session cookie)
    static final String COOKIE = "octsession";
    static final long SESSION_SECONDS = 12 * 3600;
    record Session(Access.Principal who, long expires) { }
    static final Map<String, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();   // token -> who and expiry (epoch s)
    static final Map<String, long[]> failures = new java.util.concurrent.ConcurrentHashMap<>();    // ip -> {count, lockedUntil}
    static final java.security.SecureRandom RNG = new java.security.SecureRandom();

    static String sessionToken(HttpExchange ex) {
        for (String h : ex.getRequestHeaders().getOrDefault("Cookie", List.of()))
            for (String part : h.split(";")) {
                String p = part.trim();
                if (p.startsWith(COOKIE + "=")) return p.substring(COOKIE.length() + 1);
            }
        return null;
    }

    static Access.Principal session(HttpExchange ex) {
        String tok = sessionToken(ex);
        if (tok == null) return null;
        Session s = sessions.get(tok);
        if (s == null) return null;
        if (s.expires() < Instant.now().getEpochSecond()) { sessions.remove(tok); return null; }
        Access.User u = Access.USERS.get(s.who().user());  // the user's current role, in case it changed
        return u == null ? null : Access.Principal.of(u, u.unblinded(), "session");
    }

    static Access.Principal basicAuth(HttpExchange ex) {  // still accepted for scripts (curl -u), but never prompted for
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h == null || !h.startsWith("Basic ")) return null;
        try {
            String dec = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8);
            int i = dec.indexOf(':');
            Access.User u = i > 0 ? Access.check(dec.substring(0, i), dec.substring(i + 1)) : null;
            return u == null ? null : Access.Principal.of(u, u.unblinded(), "basic");
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Who is making the request, or null; never sends a response. */
    static Access.Principal peek(HttpExchange ex) {
        if (!Access.signInRequired()) return new Access.Principal("", true, "open", Tenant.DEFAULT_ID, true);
        Access.Principal p = session(ex);
        return p != null ? p : basicAuth(ex);
    }

    /** True if the request may proceed; otherwise sends 401 (API calls) or a redirect to the sign-in page (pages). */
    static boolean authorized(HttpExchange ex) throws IOException { return principal(ex) != null; }

    /**
     * Who is making the request, or null after sending 401 (API calls) or a redirect to the sign-in page (pages).
     * With no users configured the app is open and everyone is unblinded, as before roles existed.
     */
    static Access.Principal principal(HttpExchange ex) throws IOException {
        if (!Access.signInRequired()) return new Access.Principal("", true, "open", Tenant.DEFAULT_ID, true);  // an open install: one person, who runs it
        Access.Principal p = session(ex);
        if (p == null) p = basicAuth(ex);
        if (p != null) return p;
        if (ex.getRequestURI().getPath().startsWith("/api/")) {
            json(ex, 401, Map.of("error", "Sign in required"));
        } else {
            ex.getResponseHeaders().set("Location", "/login");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        }
        return null;
    }

    static String clientIp(HttpExchange ex) {
        String fwd = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        return fwd != null ? fwd.split(",")[0].trim() : ex.getRemoteAddress().getAddress().getHostAddress();
    }

    static boolean secureRequest(HttpExchange ex) {
        return "https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"));
    }

    static void login(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        String ip = clientIp(ex);
        long now = Instant.now().getEpochSecond();
        long[] f = failures.computeIfAbsent(ip, k -> new long[]{0, 0});
        if (f[1] > now) { json(ex, 429, Map.of("error", "Too many attempts. Try again in a few minutes.")); return; }
        JsonNode b;
        try { b = M.readTree(ex.getRequestBody()); } catch (Exception e) { json(ex, 400, Map.of("error", "Invalid request")); return; }
        String user = b.path("username").asText(""), pass = b.path("password").asText("");
        Access.User u;
        if (Demo.OPEN && b.path("demo").asBoolean(false)) { user = Demo.USER; u = Access.USERS.get(Demo.USER); }   // "Continue as demo user"
        else u = Access.signInRequired() ? Access.check(user, pass) : new Access.User(user, "", true, true, Tenant.DEFAULT_ID);
        if (u != null) {
            failures.remove(ip);
            byte[] raw = new byte[32];
            RNG.nextBytes(raw);
            String tok = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            sessions.put(tok, new Session(Access.Principal.of(u, u.unblinded(), "session"), now + SESSION_SECONDS));
            sessions.entrySet().removeIf(e -> e.getValue().expires() < now);
            ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + tok + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + SESSION_SECONDS
                    + (secureRequest(ex) ? "; Secure" : ""));
            Access.Principal who = Access.Principal.of(u, u.unblinded(), "session");
            log("sign-in: " + user + " (" + who.role() + ", tenant " + u.tenant() + ") from " + ip);
            if (Demo.isDemoUser(who))   // NTFY_TOPIC: push alert. Wait briefly before answering: Cloud Run gives no CPU once the response is sent
                Notify.awaitBriefly(Notify.demoSignIn(ip, ex.getRequestHeaders().getFirst("X-Forwarded-For"), ex.getRequestHeaders().getFirst("User-Agent")));
            json(ex, 200, Map.of("ok", true, "user", user, "access", who.role()));
        } else {
            f[0]++;
            if (f[0] >= 10) { f[1] = now + 300; f[0] = 0; log("sign-in locked for 5 minutes: " + ip); }
            json(ex, 401, Map.of("error", "Wrong username or password."));
        }
    }

    static void logout(HttpExchange ex) throws IOException {
        String tok = sessionToken(ex);
        if (tok != null) sessions.remove(tok);
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        json(ex, 200, Map.of("ok", true));
    }

    // ------------------------------------------------------------------ studies (the study selector)
    /** A query parameter, URL-decoded; null when absent or blank. */
    static String param(HttpExchange ex, String name) {
        String q = Optional.ofNullable(ex.getRequestURI().getRawQuery()).orElse("");
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(name)) {
                String v = java.net.URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8).trim();
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }

    static Map<String, Object> mapOf(Object... kv) {  // like Map.of, but allows null values
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** The tenant's studies, with where each came from (studies.json). */
    static List<Map<String, Object>> studyList(Tenant t) {
        Map<String, Map<String, Object>> reg = new HashMap<>();
        for (var e : t.studies()) reg.put(String.valueOf(e.get("studyId")), e);
        Set<String> hidden = t.hiddenStudies();
        List<Map<String, Object>> out = new ArrayList<>();
        for (var r : graphStudies(t)) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            Map<String, Object> e = reg.get(String.valueOf(r.get("studyId")));
            m.put("origin", e == null ? "existing" : e.get("origin"));
            m.put("importId", e == null ? null : e.get("uploadId"));
            m.put("addedAt", e == null ? null : e.get("addedAt"));
            m.put("demo", e != null && Tenant.STARTUP_BUNDLE.equals(e.get("bundle")) && Tenant.startupIsDemo());
            m.put("asOf", t.asOf(String.valueOf(r.get("studyId"))).toString());
            m.put("hidden", hidden.contains(String.valueOf(r.get("studyId"))));
            m.put("canDelete", e != null && e.get("bundle") != null && t.mayWipe());
            out.add(m);
        }
        return out;
    }

    static List<Map<String, Object>> graphStudies(Tenant t) {
        return t.db.read("""
                MATCH (s:Study)
                CALL (s) { OPTIONAL MATCH (x:StudySubject {studyId: s.studyId}) RETURN count(x) AS subjects }
                CALL (s) { OPTIONAL MATCH (x:StudySubject {studyId: s.studyId})-[:ENROLLED_AT]->(site) RETURN count(DISTINCT site) AS sites }
                CALL (s) { OPTIONAL MATCH (s)-[:HAS_PROTOCOL_VERSION]->(pv) RETURN count(pv) AS protocolVersions }
                RETURN s.studyId AS studyId, s.title AS title, subjects, sites, protocolVersions,
                       CASE WHEN toLower(coalesce(s.sourceRef, '')) CONTAINS '.xml' THEN 'CDISC ODM'
                            WHEN toLower(coalesce(s.sourceRef, '')) CONTAINS '.json' THEN 'CDISC USDM'
                            WHEN s.sourceRef = 'typed in' THEN 'Typed in' ELSE null END AS source
                ORDER BY subjects DESC, studyId""", Map.of());
    }

    /** GET /api/studies -> the studies in the graph, and the one tools use when none is named. */
    static void studies(HttpExchange ex) throws IOException {
        Access.Principal p = principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        if (!t.ready()) { json(ex, 503, Map.of("error", "not ready")); return; }
        String[] parts = ex.getRequestURI().getPath().replaceAll("/+$", "").split("/");   // "", api, studies, {id}, {action}
        if (parts.length > 3) { studyAction(ex, p, t, java.net.URLDecoder.decode(parts[3], StandardCharsets.UTF_8), parts.length > 4 ? parts[4] : ""); return; }
        var list = studyList(t);
        String dflt = "";
        for (var s : list) if (dflt.isEmpty() && !Boolean.TRUE.equals(s.get("hidden"))) dflt = String.valueOf(s.get("studyId"));
        for (var s : list) if (s.get("studyId").equals(Mcp.DEFAULT_STUDY)) dflt = Mcp.DEFAULT_STUDY;  // CT_STUDY, when it names a study in the graph
        json(ex, 200, Map.of("studies", list, "default", dflt, "admin", p.admin(), "tenant", t.id));
    }

    /** POST /api/studies/{id}/hide {hidden: true|false} and POST /api/studies/{id}/delete, for admins. */
    static void studyAction(HttpExchange ex, Access.Principal p, Tenant t, String studyId, String action) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { json(ex, 405, Map.of("error", "Use POST")); return; }
        if (!p.admin()) { json(ex, 403, Map.of("error", "Only an admin can change the studies.")); return; }
        if (t.studies().stream().noneMatch(e -> studyId.equals(e.get("studyId")))) { json(ex, 404, Map.of("error", "No study " + studyId + " in this tenant")); return; }
        try {
            switch (action) {
                case "hide" -> {
                    byte[] body = ex.getRequestBody().readAllBytes();
                    boolean hide = body.length == 0 || M.readTree(body).path("hidden").asBoolean(true);
                    t.setHidden(studyId, hide);
                    log((hide ? "hid " : "showed ") + studyId + " in tenant " + t.id + " (" + p.user() + ")");
                }
                case "delete" -> {
                    if (!t.loadLock.tryLock()) { json(ex, 409, Map.of("error", "A load is running in this tenant; try again shortly.")); return; }
                    try {
                        List<String> gone = t.deleteStudy(studyId);
                        log("deleted " + gone + " from tenant " + t.id + " (" + p.user() + ")");
                    } finally {
                        t.loadLock.unlock();
                    }
                }
                default -> { json(ex, 404, Map.of("error", "Unknown action " + action)); return; }
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            json(ex, 409, Map.of("error", String.valueOf(e.getMessage())));
            return;
        } catch (Exception e) {
            log("study " + action + " failed: " + e);
            json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
            return;
        }
        json(ex, 200, Map.of("ok", true, "studies", studyList(t), "subjects", t.status.get("subjects")));
    }

    /** The study ID the page selected, if it names a study in the graph; null means all studies. */
    static String selectedStudy(Tenant t, JsonNode body) {
        String s = body.path("study").asText("").trim();
        if (s.isEmpty() || s.equalsIgnoreCase("all")) return null;
        return t.db.read("MATCH (s:Study {studyId: $s}) RETURN s.studyId AS id", Map.of("s", s)).isEmpty() ? null : s;
    }

    // ------------------------------------------------------------------ HTTP helpers
    static boolean eq(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static void json(HttpExchange ex, int code, Object body) throws IOException {
        byte[] b = M.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(b); }
    }

    static final Map<String, String> TYPES = Map.of("html", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8", "json", "application/json", "svg", "image/svg+xml", "png", "image/png");

    static void staticFile(HttpExchange ex) throws IOException {
        String p = ex.getRequestURI().getPath();
        if (Demo.warming() && (p.equals("/") || p.equals("/index.html") || p.equals("/login") || p.equals("/login.html"))) {
            Demo.startingPage(ex);   // after a cold start: a page that waits for the data to load, then reloads
            return;
        }
        if (p.equals("/login")) p = "/login.html";
        boolean open = p.equals("/login.html") || p.equals("/favicon.svg");
        if (!open && !authorized(ex)) return;
        if (p.equals("/")) p = "/index.html";
        if (p.contains("..")) { ex.sendResponseHeaders(400, -1); ex.close(); return; }
        try (InputStream in = App.class.getResourceAsStream("/static" + p)) {
            if (in == null) { ex.sendResponseHeaders(404, -1); ex.close(); return; }
            byte[] b = in.readAllBytes();
            String ext = p.substring(p.lastIndexOf('.') + 1);
            ex.getResponseHeaders().set("Content-Type", TYPES.getOrDefault(ext, "application/octet-stream"));
            // revalidate every time: a browser must not keep a page or script from an older build (or a sign-in redirect)
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        }
    }

    // ------------------------------------------------------------------ ODM source files (the "ODM files" tab)
    static final String SOURCES_DIR = env("SOURCES_DIR", "");   // a folder with *.xml + manifest.json; default: the copies in the jar

    static InputStream source(String name) throws IOException {
        if (!SOURCES_DIR.isBlank()) {
            Path p = Path.of(SOURCES_DIR, name).normalize();
            return p.startsWith(Path.of(SOURCES_DIR).normalize()) && Files.exists(p) ? Files.newInputStream(p) : null;
        }
        return App.class.getResourceAsStream("/sources/odm/" + name);
    }

    /** GET /api/sources -> manifest; GET /api/sources/odm/{file}[?download=1] -> the ODM XML exactly as loaded. */
    static void sources(HttpExchange ex) throws IOException {
        Access.Principal p = principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        String path = ex.getRequestURI().getPath();
        ArrayNode files = M.createArrayNode();
        boolean startup = t.studies().stream().anyMatch(e -> Tenant.STARTUP_BUNDLE.equals(e.get("bundle")));
        if (startup) try (InputStream in = source("manifest.json")) {   // the startup bundle's ODM files, while its studies are here
            if (in != null) files.addAll((ArrayNode) M.readTree(in).path("files"));
        }
        for (var f : Imports.sourceFiles(t)) files.add(M.valueToTree(f));   // and those of the studies added in the app
        if (path.equals("/api/sources") || path.equals("/api/sources/")) { json(ex, 200, Map.of("files", files)); return; }
        String name = java.net.URLDecoder.decode(path.startsWith("/api/sources/odm/") ? path.substring("/api/sources/odm/".length()) : "", StandardCharsets.UTF_8);
        boolean listed = false;
        for (JsonNode f : files) listed |= f.path("name").asText().equals(name);
        if (!listed) { json(ex, 404, Map.of("error", "No ODM file named '" + name + "'")); return; }  // only files in the manifest
        Path imported = name.startsWith("imports/") ? Imports.sourceFile(t, name) : null;
        try (InputStream in = imported != null ? Files.newInputStream(imported) : source(name)) {
            if (in == null) { json(ex, 404, Map.of("error", "File missing: " + name)); return; }
            byte[] b = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "application/xml; charset=utf-8");
            String q = ex.getRequestURI().getQuery();
            if (q != null && q.contains("download=1")) ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + name.substring(name.lastIndexOf('/') + 1) + "\"");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        }
    }

    // ------------------------------------------------------------------ chat
    static String systemPrompt(Tenant t, String study, Access.Principal who) {
        StringBuilder studies = new StringBuilder();
        boolean designOnly = false;
        for (var s : studyList(t)) {
            if (Boolean.TRUE.equals(s.get("hidden")) && !s.get("studyId").equals(study)) continue;   // hidden: not offered to the assistant
            if (s.get("studyId").equals(study) && ((Number) s.get("subjects")).longValue() == 0) designOnly = true;
            studies.append("\n  - ").append(s.get("studyId")).append(": ").append(s.get("title")).append(Boolean.TRUE.equals(s.get("demo")) ? " [demo study, synthetic data]" : "")
                    .append(" [dates as of ").append(t.asOf(String.valueOf(s.get("studyId")))).append("] (")
                    .append(((Number) s.get("subjects")).longValue() == 0 ? "design only, no subject data" : s.get("subjects") + " subjects at " + s.get("sites") + " sites")
                    .append(s.get("source") != null ? ", from " + s.get("source") : "").append(")");
        }
        String scope = study != null
                ? "The user has selected study " + study + " in the app. Tools that take a `study` get " + study + " when you leave it out. "
                  + "If the question names another study, pass that study explicitly; otherwise answer for " + study + " and say so. "
                  + (designOnly
                     ? study + " has design data only: no subjects, sites, visits that happened, values, adverse events, deviations, doses or kits. "
                       + "For questions about those, start by saying " + study + " has no subject data (an empty tool result means that, not that all is well), "
                       + "and suggest choosing a study with subject data at the top."
                     : "Subject, visit and site questions are about " + study + ".")
                : "The user is looking at all studies. Tools that take one `study` use the study with subject data when you leave it out; "
                  + "say which study an answer covers, and when the question could mean more than one study, cover each or ask.";
        return Tools.INSTRUCTIONS + "\n\n" + """
                You are the assistant inside "Trial Conduct chat", used by clinical operations and data management staff.
                - Answer with tool results only. Cite evidence inline: subject keys (e.g. S01-1011), visit OIDs (SE.W12), item OIDs, record keys.
                - Prefer a short direct answer first, then a compact table or bullet list of the evidence. Use Markdown.
                - Date logic (visits due, overdue, query age) uses each study's as-of date, listed with the studies below and reported as as_of by every tool: today (%s) for live studies, a fixed date for demo studies.
                - If a question is outside the data (billing is not modelled), say so plainly.
                - Studies in the graph:%s
                - Scope: %s""".formatted(today(), studies, scope) + (UI ? "\n" + UI_NOTE : "") + (who.unblinded() ? "" : "\n" + Access.BLINDED_NOTE);
    }

    static final String UI_NOTE = """
            - When the answer is a list of deviations, visits due, adverse events or sites, a study's overview, or one subject's history,
              call show_view so the user gets an interactive panel (sortable table, metric cards, timeline) with drill-down buttons.
              When the user asks to prepare a monitoring visit to a site ("prepare my S01 visit"), call show_view with view visit_prep and the site.
              For what is open, new or resolved over time ("what's new since yesterday", "open findings"), call show_view with view findings.
              When the user proposes a protocol change ("what if we widen the Week 8 window to ±7 days"), call propose_amendment if you
              have it: the user gets the draft to check and run. Never call a what-if run yourself; amendment_impact shows a saved run.
              For how the study is moving onto its newest protocol version (who still needs re-consent, lagging sites), call show_view
              with view transition_watch; to set two saved what-ifs side by side, view whatif_compare.
              Then answer in a few sentences with the key evidence; don't repeat the panel's table in Markdown.""";

    /** Tools whose definition has a `study` parameter: the selected study is filled in when the model leaves it out. */
    static Set<String> studyTools(ArrayNode defs) {
        Set<String> out = new HashSet<>();
        for (JsonNode d : defs) if (d.path("function").path("parameters").path("properties").has("study")) out.add(d.path("function").path("name").asText());
        return out;
    }

    static void chat(HttpExchange ex) throws IOException {
        Access.Principal who = principal(ex);
        if (who == null) return;
        if (!"POST".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        if (!CHAT) { json(ex, 503, Map.of("error", "Chat is turned off on this server because no OPENAI_API_KEY is set. The Graph, the study files and the MCP endpoint (/mcp) still work.")); return; }
        Tenant t = Tenant.of(who);
        if (!t.ready()) { json(ex, 503, Map.of("error", "Not ready: " + t.status.get("phase") + " " + t.status.get("detail"))); return; }
        JsonNode body;
        try { body = M.readTree(ex.getRequestBody()); } catch (Exception e) { json(ex, 400, Map.of("error", "Invalid JSON")); return; }
        List<JsonNode> history = new ArrayList<>();
        for (JsonNode m : body.path("messages")) {
            String role = m.path("role").asText();
            if ((role.equals("user") || role.equals("assistant")) && m.path("content").isTextual()) history.add(m);
        }
        if (history.isEmpty() || !history.get(history.size() - 1).path("role").asText().equals("user")) {
            json(ex, 400, Map.of("error", "Send messages ending with a user message.")); return;
        }
        // a saved chat: its stored messages are the history, and the question is the last message sent
        String chatId = body.path("chatId").asText("");
        ObjectNode saved = null;
        if (!chatId.isBlank()) {
            saved = Chats.get(t, who, chatId);
            if (saved == null) { json(ex, 404, Map.of("error", "No such chat")); return; }
            JsonNode question = history.get(history.size() - 1);
            history = new ArrayList<>();
            for (JsonNode m : saved.path("messages")) history.add(m);
            history.add(question);
        }
        String capped = Demo.takeQuestion(clientIp(ex));
        if (capped != null) { json(ex, 429, Map.of("error", capped)); return; }
        if (history.size() > 20) history = history.subList(history.size() - 20, history.size());
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream out = ex.getResponseBody()) {
            ArrayNode messages = M.createArrayNode();
            String study = saved != null ? selectedStudy(t, M.createObjectNode().put("study", saved.path("study").asText())) : selectedStudy(t, body);
            String question = history.get(history.size() - 1).path("content").asText();
            List<Map<String, Object>> steps = new ArrayList<>();
            messages.addObject().put("role", "system").put("content", systemPrompt(t, study, who));
            for (JsonNode m : history) messages.addObject().put("role", m.get("role").asText()).put("content", m.get("content").asText());
            ArrayNode defs = Access.definitions(t.tools, who.unblinded());
            if (UI) defs.add(Views.definition());   // answers drawn as A2UI panels (chat only, not /mcp)
            if (UI && WhatIfDraft.offered(who)) defs.add(WhatIfDraft.definition());   // drafts an amendment; never runs it
            Set<String> scoped = studyTools(defs);
            ArrayNode panels = M.createArrayNode();
            try {
                for (int round = 0; round <= MAX_ROUNDS; round++) {
                    ObjectNode req = M.createObjectNode().put("model", MODEL);
                    req.set("messages", messages);
                    req.set("tools", defs);
                    req.put("tool_choice", round == MAX_ROUNDS ? "none" : "auto");
                    JsonNode resp = openai(req);
                    JsonNode msg = resp.path("choices").path(0).path("message");
                    ObjectNode keep = M.createObjectNode().put("role", "assistant");
                    keep.set("content", msg.path("content"));
                    if (msg.has("tool_calls") && msg.get("tool_calls").size() > 0) keep.set("tool_calls", msg.get("tool_calls"));
                    messages.add(keep);
                    if (!keep.has("tool_calls")) {
                        String answer = msg.path("content").asText("");
                        // save the question and answer (with the lookups behind it) to the chat, or start one
                        if (saved == null) saved = Chats.create(who, study, question);
                        ArrayNode sm = (ArrayNode) saved.get("messages");
                        sm.addObject().put("role", "user").put("content", question);
                        ObjectNode a = sm.addObject().put("role", "assistant").put("content", answer);
                        a.set("tools", M.valueToTree(steps));
                        if (!panels.isEmpty()) a.set("ui", panels);
                        try {
                            Chats.save(t, who, saved);
                            send(out, "chat", Map.of("id", saved.get("id").asText(), "title", saved.get("title").asText(), "study", saved.get("study").asText()));
                        } catch (IOException e) { log("can't save chat: " + e.getMessage()); }
                        send(out, "answer", Map.of("content", answer, "usage", resp.path("usage")));
                        break;
                    }
                    for (JsonNode call : msg.get("tool_calls")) {
                        String id = call.path("id").asText(), name = call.path("function").path("name").asText();
                        Map<String, Object> args;
                        try { args = M.convertValue(M.readTree(call.path("function").path("arguments").asText("{}")), Map.class); }
                        catch (Exception e) { args = new HashMap<>(); }
                        if (args == null) args = new HashMap<>();
                        if (study != null && scoped.contains(name) && (args.get("study") == null || String.valueOf(args.get("study")).isBlank())) args.put("study", study);
                        send(out, "tool_call", Map.of("id", id, "name", name, "args", args));
                        Map<String, Object> result;
                        if (UI && (name.equals("show_view") || name.equals("propose_amendment"))) {
                            // the view's tool runs as this user (blinding applies); the page gets the panel, the model the data
                            Views.Panel panel = name.equals("propose_amendment") ? WhatIfDraft.propose(t, who, args, question)
                                    : Views.render(t, who, String.valueOf(args.get("view")), args);
                            result = panel.result();
                            if (panel.ok()) {
                                ObjectNode pj = Views.panelJson(panel);
                                if (panels.size() < 6) { panels.add(pj); send(out, "a2ui", pj); }
                                result = new LinkedHashMap<>(result);
                                result.put("display", "The user now sees this as an interactive panel (" + panel.title()
                                        + ") under your answer. Keep your text short: the headline and the evidence that matters; don't repeat the table.");
                            }
                        } else result = Access.call(t.toolsFor(args), name, args, who);
                        String text = M.writerWithDefaultPrettyPrinter().writeValueAsString(result);
                        boolean isError = result.containsKey("error");
                        send(out, "tool_result", Map.of("id", id, "name", name, "isError", isError, "chars", text.length(),
                                "preview", text.substring(0, Math.min(6000, text.length()))));
                        steps.add(mapOf("id", id, "name", name, "args", args, "isError", isError, "chars", text.length(),
                                "preview", text.substring(0, Math.min(6000, text.length()))));
                        messages.addObject().put("role", "tool").put("tool_call_id", id)
                                .put("content", text.substring(0, Math.min(MAX_TOOL_CHARS, text.length())));
                    }
                }
            } catch (Exception e) {
                log("chat error: " + e.getMessage());
                send(out, "error", Map.of("message", String.valueOf(e.getMessage())));
            }
            send(out, "done", Map.of());
        }
    }

    static void send(OutputStream out, String event, Object data) throws IOException {
        out.write(("event: " + event + "\ndata: " + M.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** One model turn. Takes and returns the chat-completions shape; with OPENAI_API=responses it goes through /v1/responses. */
    static JsonNode openai(ObjectNode req) throws Exception {
        if (!OPENAI_API.equals("responses")) return post("/chat/completions", req);
        return fromResponses(post("/responses", toResponses(req)));
    }

    /** chat-completions request (model, messages, tools, tool_choice) to a Responses API request. */
    static ObjectNode toResponses(ObjectNode req) {
        ObjectNode r = M.createObjectNode().put("model", req.path("model").asText()).put("store", false);
        ArrayNode input = r.putArray("input");
        for (JsonNode m : req.path("messages")) {
            String role = m.path("role").asText();
            if (role.equals("tool")) {
                input.addObject().put("type", "function_call_output").put("call_id", m.path("tool_call_id").asText())
                        .put("output", m.path("content").asText(""));
                continue;
            }
            String content = m.path("content").isTextual() ? m.path("content").asText() : "";
            if (!content.isEmpty()) input.addObject().put("role", role).put("content", content);
            for (JsonNode c : m.path("tool_calls"))
                input.addObject().put("type", "function_call").put("call_id", c.path("id").asText())
                        .put("name", c.path("function").path("name").asText())
                        .put("arguments", c.path("function").path("arguments").asText("{}"));
        }
        if (req.has("tools")) {
            ArrayNode tools = r.putArray("tools");
            for (JsonNode t : req.path("tools")) {
                ObjectNode f = ((ObjectNode) t.path("function")).deepCopy();
                f.put("type", "function");
                tools.add(f);
            }
        }
        if (req.has("tool_choice")) r.set("tool_choice", req.get("tool_choice"));
        if (!REASONING_EFFORT.isBlank() && reasoningModel(r.path("model").asText()))
            r.putObject("reasoning").put("effort", REASONING_EFFORT);
        return r;
    }

    /** gpt-4.x and gpt-3.5 take no reasoning settings; the o-series and gpt-5 on do. */
    static boolean reasoningModel(String model) {
        return !(model.startsWith("gpt-4") || model.startsWith("gpt-3"));
    }

    /** Responses API result back to the chat-completions shape the chat loop reads. */
    static JsonNode fromResponses(JsonNode resp) {
        StringBuilder text = new StringBuilder();
        ArrayNode calls = M.createArrayNode();
        for (JsonNode item : resp.path("output")) {
            String type = item.path("type").asText();
            if (type.equals("message")) {
                for (JsonNode c : item.path("content")) if (c.path("type").asText().equals("output_text")) text.append(c.path("text").asText());
            } else if (type.equals("function_call")) {
                ObjectNode c = calls.addObject().put("id", item.path("call_id").asText()).put("type", "function");
                c.putObject("function").put("name", item.path("name").asText()).put("arguments", item.path("arguments").asText("{}"));
            }
        }
        ObjectNode out = M.createObjectNode();
        ObjectNode msg = out.putArray("choices").addObject().putObject("message").put("role", "assistant");
        if (text.length() > 0 || calls.isEmpty()) msg.put("content", text.toString()); else msg.putNull("content");
        if (!calls.isEmpty()) msg.set("tool_calls", calls);
        JsonNode u = resp.path("usage");
        out.putObject("usage").put("prompt_tokens", u.path("input_tokens").asInt())
                .put("completion_tokens", u.path("output_tokens").asInt()).put("total_tokens", u.path("total_tokens").asInt())
                .put("reasoning_tokens", u.path("output_tokens_details").path("reasoning_tokens").asInt());
        return out;
    }

    static JsonNode post(String path, ObjectNode req) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create(OPENAI_BASE + path))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", "Bearer " + OPENAI_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(req))).build();
        HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            String detail = resp.body();
            try { detail = M.readTree(resp.body()).path("error").path("message").asText(detail); } catch (Exception ignored) { }
            throw new IOException("OpenAI API error " + resp.statusCode() + ": " + detail);
        }
        return M.readTree(resp.body());
    }
}
