package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A small OAuth 2.1 authorization server for the /mcp endpoint, so Claude and ChatGPT custom connectors can sign
 * people in with their Trial Conduct username and password:
 * <ul>
 *   <li>discovery: /.well-known/oauth-protected-resource (RFC 9728) and /.well-known/oauth-authorization-server (RFC 8414)</li>
 *   <li>dynamic client registration: POST /oauth/register (RFC 7591)</li>
 *   <li>authorization code with PKCE (S256 only): GET/POST /oauth/authorize, POST /oauth/token, plus refresh tokens</li>
 * </ul>
 * Nothing is stored: client IDs, codes and tokens are signed with a key kept in DATA_DIR (or MCP_SIGNING_KEY), so
 * they survive restarts. Rotating the key signs everyone out and voids every registered client. Each token carries
 * the user and whether it's unblinded; the user's current role is checked again on every request, so removing a
 * user or making them blinded takes effect at once.
 */
final class OAuth {
    private OAuth() { }

    static final ObjectMapper M = new ObjectMapper();
    static final long CODE_SECONDS = 300, ACCESS_SECONDS = 3600, REFRESH_SECONDS = 30L * 24 * 3600;
    static final String SCOPE_READ = "trial.read", SCOPE_UNBLINDED = "trial.unblinded";
    static final List<String> REDIRECT_HOSTS = Arrays.stream(App.env("MCP_OAUTH_REDIRECT_HOSTS",
                    "claude.ai,claude.com,chatgpt.com,chat.openai.com,localhost,127.0.0.1").split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).map(String::toLowerCase).toList();
    static final Map<String, Long> usedCodes = new ConcurrentHashMap<>();  // code id -> expiry: each code works once
    private static byte[] key;

    /** OAuth is on when there are users to sign in as (APP_PASSWORD or APP_USERS_FILE), unless MCP_OAUTH=false. */
    static boolean enabled() {
        return Access.signInRequired() && Boolean.parseBoolean(App.env("MCP_OAUTH", "true"));
    }

    static void init(Path dataDir) throws IOException {
        String k = App.env("MCP_SIGNING_KEY", "");
        if (!k.isBlank()) { key = k.getBytes(StandardCharsets.UTF_8); return; }
        Path f = dataDir.resolve("oauth-signing.key");
        if (!Files.exists(f)) {
            byte[] raw = new byte[32];
            App.RNG.nextBytes(raw);
            Files.writeString(f, Base64.getEncoder().encodeToString(raw));
            try { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException ignored) { }
            App.log("created OAuth signing key " + f);
        }
        key = Base64.getDecoder().decode(Files.readString(f).trim());
    }

    // ------------------------------------------------------------------ signed blobs
    static String sign(ObjectNode payload) {
        String body = b64(M.valueToTree(payload).toString().getBytes(StandardCharsets.UTF_8));
        return body + "." + b64(hmac(body));
    }

    /** The payload if the signature is good, the type matches and it hasn't expired; otherwise null. */
    static JsonNode verify(String token, String type) {
        if (token == null || key == null) return null;
        int i = token.lastIndexOf('.');
        if (i <= 0) return null;
        String body = token.substring(0, i);
        try {
            if (!MessageDigest.isEqual(hmac(body), Base64.getUrlDecoder().decode(token.substring(i + 1)))) return null;
            JsonNode p = M.readTree(Base64.getUrlDecoder().decode(body));
            if (!type.equals(p.path("typ").asText())) return null;
            if (p.has("exp") && p.get("exp").asLong() < now()) return null;
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] hmac(String s) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    static long now() { return Instant.now().getEpochSecond(); }

    static String randomId() {
        byte[] b = new byte[16];
        App.RNG.nextBytes(b);
        return b64(b);
    }

    // ------------------------------------------------------------------ the bearer token on /mcp
    /** The principal for an OAuth access token, or null. The user must still exist; their current role caps the token's. */
    static Access.Principal principal(String token) {
        JsonNode p = verify(token, "at");
        if (p == null) return null;
        Access.User u = Access.USERS.get(p.path("u").asText());
        if (u == null) return null;
        return new Access.Principal(u.name(), p.path("ub").asBoolean() && u.unblinded(), "oauth");
    }

    // ------------------------------------------------------------------ URLs
    /** This server's public base URL: PUBLIC_URL, else from the request (honouring X-Forwarded-Proto/Host from a proxy). */
    static String base(HttpExchange ex) {
        String pub = App.env("PUBLIC_URL", "");
        if (!pub.isBlank()) return pub.replaceAll("/+$", "");
        var h = ex.getRequestHeaders();
        String proto = Optional.ofNullable(h.getFirst("X-Forwarded-Proto")).map(s -> s.split(",")[0].trim()).orElse("http");
        String host = Optional.ofNullable(h.getFirst("X-Forwarded-Host")).map(s -> s.split(",")[0].trim()).orElse(h.getFirst("Host"));
        return proto + "://" + (host == null ? "localhost:" + App.PORT : host);
    }

    static String resourceMetadataUrl(HttpExchange ex) { return base(ex) + "/.well-known/oauth-protected-resource/mcp"; }

    // ------------------------------------------------------------------ discovery
    static void protectedResource(HttpExchange ex) throws IOException {
        if (!enabled()) { App.json(ex, 404, Map.of("error", "OAuth is not enabled")); return; }
        String b = base(ex);
        App.json(ex, 200, Map.of("resource", b + "/mcp", "authorization_servers", List.of(b), "scopes_supported", List.of(SCOPE_READ, SCOPE_UNBLINDED),
                "bearer_methods_supported", List.of("header"), "resource_name", "Trial Conduct"));
    }

    static void authorizationServer(HttpExchange ex) throws IOException {
        if (!enabled()) { App.json(ex, 404, Map.of("error", "OAuth is not enabled")); return; }
        String b = base(ex);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("issuer", b);
        m.put("authorization_endpoint", b + "/oauth/authorize");
        m.put("token_endpoint", b + "/oauth/token");
        m.put("registration_endpoint", b + "/oauth/register");
        m.put("scopes_supported", List.of(SCOPE_READ, SCOPE_UNBLINDED));
        m.put("response_types_supported", List.of("code"));
        m.put("response_modes_supported", List.of("query"));
        m.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        m.put("token_endpoint_auth_methods_supported", List.of("none", "client_secret_post", "client_secret_basic"));
        m.put("code_challenge_methods_supported", List.of("S256"));
        m.put("service_documentation", b + "/#about");
        App.json(ex, 200, m);
    }

    // ------------------------------------------------------------------ dynamic client registration
    static boolean redirectAllowed(String uri) {
        try {
            URI u = URI.create(uri);
            String host = Optional.ofNullable(u.getHost()).orElse("").toLowerCase();
            boolean local = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1");
            if (u.getFragment() != null) return false;
            if (!"https".equals(u.getScheme()) && !(local && "http".equals(u.getScheme()))) return false;
            if (REDIRECT_HOSTS.contains("*")) return true;
            for (String h : REDIRECT_HOSTS) if (host.equals(h) || host.endsWith("." + h)) return true;
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static void register(HttpExchange ex) throws IOException {
        if (!enabled()) { App.json(ex, 404, Map.of("error", "OAuth is not enabled")); return; }
        if (!"POST".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        JsonNode b;
        try { b = M.readTree(ex.getRequestBody()); } catch (Exception e) { oauthError(ex, 400, "invalid_client_metadata", "Body must be JSON"); return; }
        List<String> uris = new ArrayList<>();
        for (JsonNode u : b.path("redirect_uris")) uris.add(u.asText());
        if (uris.isEmpty()) { oauthError(ex, 400, "invalid_redirect_uri", "Give at least one redirect_uri"); return; }
        for (String u : uris)
            if (!redirectAllowed(u)) {
                App.log("oauth: refused client registration for redirect " + u);
                oauthError(ex, 400, "invalid_redirect_uri", "Redirect URI not allowed: " + u + " (allowed hosts: MCP_OAUTH_REDIRECT_HOSTS)");
                return;
            }
        String method = b.path("token_endpoint_auth_method").asText("client_secret_post");
        if (!List.of("none", "client_secret_post", "client_secret_basic").contains(method)) method = "client_secret_post";
        String name = b.path("client_name").asText("MCP client");
        if (name.length() > 100) name = name.substring(0, 100);
        ObjectNode c = M.createObjectNode().put("typ", "client").put("n", name).put("am", method).put("iat", now()).put("id", randomId());
        ArrayNode ru = c.putArray("ru");
        uris.forEach(ru::add);
        String clientId = sign(c);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client_id", clientId);
        out.put("client_id_issued_at", now());
        if (!method.equals("none")) {
            out.put("client_secret", clientSecret(clientId));
            out.put("client_secret_expires_at", 0);
        }
        out.put("client_name", name);
        out.put("redirect_uris", uris);
        out.put("token_endpoint_auth_method", method);
        out.put("grant_types", List.of("authorization_code", "refresh_token"));
        out.put("response_types", List.of("code"));
        out.put("scope", SCOPE_READ + " " + SCOPE_UNBLINDED);
        App.log("oauth: registered client '" + name + "' for " + uris);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        App.json(ex, 201, out);
    }

    static String clientSecret(String clientId) { return b64(hmac("secret|" + clientId)); }

    // ------------------------------------------------------------------ authorize (the sign-in page)
    static void authorize(HttpExchange ex) throws IOException {
        if (!enabled()) { page(ex, 404, "Not available", "<p>OAuth sign-in is not enabled on this server.</p>"); return; }
        boolean post = "POST".equals(ex.getRequestMethod());
        Map<String, String> q = post ? form(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                : form(Optional.ofNullable(ex.getRequestURI().getRawQuery()).orElse(""));
        JsonNode client = verify(q.get("client_id"), "client");
        if (client == null) { page(ex, 400, "Unknown app", "<p>This app isn't registered here, or its registration has expired. Remove the connector and add it again.</p>"); return; }
        List<String> uris = new ArrayList<>();
        client.path("ru").forEach(u -> uris.add(u.asText()));
        String redirect = q.getOrDefault("redirect_uri", uris.size() == 1 ? uris.get(0) : "");
        if (!uris.contains(redirect)) { page(ex, 400, "Wrong redirect", "<p>The app asked to send you back to an address it didn't register.</p>"); return; }
        String state = q.get("state");
        if (!"code".equals(q.get("response_type"))) { redirectError(ex, redirect, state, "unsupported_response_type", "Only response_type=code is supported"); return; }
        if (q.get("code_challenge") == null || !"S256".equals(q.getOrDefault("code_challenge_method", ""))) {
            redirectError(ex, redirect, state, "invalid_request", "PKCE with code_challenge_method=S256 is required"); return;
        }
        String clientName = client.path("n").asText("MCP client");
        boolean askedUnblinded = Arrays.asList(q.getOrDefault("scope", "").split(" ")).contains(SCOPE_UNBLINDED);
        if (!post) { signInPage(ex, q, clientName, redirect, askedUnblinded, null); return; }

        String ip = App.clientIp(ex);
        long t = now();
        long[] f = App.failures.computeIfAbsent(ip, k -> new long[]{0, 0});
        if (f[1] > t) { signInPage(ex, q, clientName, redirect, askedUnblinded, "Too many attempts. Try again in a few minutes."); return; }
        if ("deny".equals(q.get("action"))) { redirectError(ex, redirect, state, "access_denied", "The user said no"); return; }
        Access.User u = Access.check(q.getOrDefault("username", "").trim(), q.getOrDefault("password", ""));
        if (u == null) {
            f[0]++;
            if (f[0] >= 10) { f[1] = t + 300; f[0] = 0; App.log("sign-in locked for 5 minutes: " + ip); }
            signInPage(ex, q, clientName, redirect, askedUnblinded, "Wrong username or password.");
            return;
        }
        App.failures.remove(ip);
        boolean wantUnblinded = "on".equals(q.get("unblinded"));
        if (wantUnblinded && !u.unblinded()) { signInPage(ex, q, clientName, redirect, true, "Your account has blinded access. Untick unblinded access to continue."); return; }
        ObjectNode code = M.createObjectNode().put("typ", "code").put("id", randomId()).put("cid", sha(q.get("client_id"))).put("ru", redirect)
                .put("cc", q.get("code_challenge")).put("u", u.name()).put("ub", wantUnblinded).put("exp", t + CODE_SECONDS);
        if (q.get("resource") != null) code.put("res", q.get("resource"));
        App.log("oauth: " + u.name() + " connected '" + clientName + "' (" + (wantUnblinded ? "unblinded" : "blinded") + ") from " + ip);
        redirect(ex, redirect, "code=" + enc(sign(code)) + (state != null ? "&state=" + enc(state) : "") + "&iss=" + enc(base(ex)));
    }

    static void signInPage(HttpExchange ex, Map<String, String> q, String clientName, String redirect, boolean unblinded, String error) throws IOException {
        URI r = URI.create(redirect);
        String host = r.getHost();
        StringBuilder hidden = new StringBuilder();
        for (String k : List.of("response_type", "client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method", "scope", "resource"))
            if (q.get(k) != null) hidden.append("<input type=\"hidden\" name=\"").append(k).append("\" value=\"").append(esc(q.get(k))).append("\">");
        String body = """
                <p class="lede"><b>%s</b> wants to read the Trial Conduct graph as you. After you sign in you'll be sent back to <b>%s</b>.</p>
                <form method="post" action="/oauth/authorize">%s
                  <label>Username<input name="username" autocomplete="username" required autofocus value="%s"></label>
                  <label>Password<input name="password" type="password" autocomplete="current-password" required></label>
                  <label class="check"><input type="checkbox" name="unblinded"%s> Include unblinded tools (dosing, drug accountability, Cypher queries). Only for unblinded accounts.</label>
                  %s
                  <div class="row"><button name="action" value="allow" type="submit">Sign in and allow</button><button class="ghost" name="action" value="deny" type="submit" formnovalidate>Cancel</button></div>
                </form>
                <p class="foot">Access is read-only. Without unblinded tools, arm assignment is hidden. You can disconnect at any time in the app's connector settings.</p>"""
                .formatted(esc(clientName), esc(host), hidden, esc(q.getOrDefault("username", "")), unblinded ? " checked" : "",
                        error == null ? "" : "<div class=\"error\">" + esc(error) + "</div>");
        // The form posts to us and we answer with a 302 to the client's redirect URI. Browsers apply CSP form-action
        // to that redirect too, so the client's (registered, already checked) origin must be allowed or the browser
        // silently stays on this page.
        String origin = r.getScheme() != null && r.getRawAuthority() != null && r.getRawAuthority().matches("[A-Za-z0-9.\\-:\\[\\]]+")
                ? " " + r.getScheme() + "://" + r.getRawAuthority() : "";
        page(ex, error == null ? 200 : 401, "Connect to Trial Conduct", body, origin);
    }

    static void page(HttpExchange ex, int code, String title, String body) throws IOException { page(ex, code, title, body, ""); }

    static void page(HttpExchange ex, int code, String title, String body, String formActionExtra) throws IOException {
        String html = """
                <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s · Trial Conduct</title><link rel="icon" href="/favicon.svg" type="image/svg+xml"><style>
                :root{--bg:#f4f6f7;--panel:#fff;--ink:#15232b;--muted:#5d6d75;--line:#d6dde1;--accent:#0e6f74;--accent-ink:#fff;--err:#b3261e;--err-soft:#fbe3e1;
                --sans:ui-sans-serif,system-ui,-apple-system,"Segoe UI",Roboto,"Helvetica Neue",Arial,sans-serif}
                @media (prefers-color-scheme: dark){:root{--bg:#0f171b;--panel:#16222a;--ink:#e3ebee;--muted:#93a4ac;--line:#2a3a43;--accent:#4fc1c4;--accent-ink:#0f171b;--err:#ff8a80;--err-soft:#3d1c1a;color-scheme:dark}}
                *{box-sizing:border-box}html,body{height:100%%}body{margin:0;background:var(--bg);color:var(--ink);font:15px/1.5 var(--sans);display:grid;place-items:center;padding:16px}
                .card{width:100%%;max-width:420px;background:var(--panel);border:1px solid var(--line);border-radius:14px;padding:28px 26px 22px;display:grid;gap:16px}
                .brand{display:flex;align-items:center;gap:10px}.brand img{width:30px;height:30px}.brand h1{margin:0;font-size:18px;font-weight:650}
                .lede{margin:0;color:var(--muted);font-size:14px}.lede b{color:var(--ink)}form{display:grid;gap:14px}
                label{display:grid;gap:5px;font-size:13px;font-weight:600}label.check{display:flex;gap:8px;align-items:flex-start;font-weight:400;color:var(--muted)}
                input{font:inherit;font-weight:400;padding:10px 12px;border:1px solid var(--line);border-radius:9px;background:var(--bg);color:var(--ink)}
                label.check input{margin-top:3px}
                input:focus-visible,button:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
                .row{display:flex;gap:10px}button{flex:1;font:inherit;font-weight:600;border:0;border-radius:9px;padding:11px;background:var(--accent);color:var(--accent-ink);cursor:pointer}
                button.ghost{flex:0 0 auto;background:transparent;color:var(--ink);border:1px solid var(--line)}
                .error{background:var(--err-soft);color:var(--err);border-radius:8px;padding:8px 10px;font-size:14px}
                .foot{margin:0;color:var(--muted);font-size:12px;border-top:1px solid var(--line);padding-top:12px}
                </style></head><body><main class="card"><div class="brand"><img src="/favicon.svg" alt=""><h1>%s</h1></div>%s</main></body></html>"""
                .formatted(esc(title), esc(title), body);
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", "text/html; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Frame-Options", "DENY");
        h.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src 'self'; form-action 'self'" + formActionExtra + "; frame-ancestors 'none'");
        h.set("Referrer-Policy", "no-referrer");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(b); }
    }

    // ------------------------------------------------------------------ token
    static void token(HttpExchange ex) throws IOException {
        if (!enabled()) { App.json(ex, 404, Map.of("error", "OAuth is not enabled")); return; }
        if (!"POST".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); ex.close(); return; }
        Map<String, String> f = form(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        // client authentication: client_secret_basic, client_secret_post, or none (public client with PKCE)
        String clientId = f.get("client_id"), secret = f.get("client_secret");
        String basic = ex.getRequestHeaders().getFirst("Authorization");
        if (basic != null && basic.startsWith("Basic ")) {
            try {
                String dec = new String(Base64.getDecoder().decode(basic.substring(6).trim()), StandardCharsets.UTF_8);
                int i = dec.indexOf(':');
                clientId = URLDecoder.decode(dec.substring(0, i), StandardCharsets.UTF_8);
                secret = URLDecoder.decode(dec.substring(i + 1), StandardCharsets.UTF_8);
            } catch (Exception e) { oauthError(ex, 401, "invalid_client", "Bad Basic credentials"); return; }
        }
        JsonNode client = verify(clientId, "client");
        if (client == null) { oauthError(ex, 401, "invalid_client", "Unknown client_id; register again"); return; }
        if (!"none".equals(client.path("am").asText()) && (secret == null || !Access.eq(secret, clientSecret(clientId)))) {
            oauthError(ex, 401, "invalid_client", "Wrong or missing client_secret"); return;
        }
        String grant = f.getOrDefault("grant_type", "");
        String user;
        boolean unblinded;
        String resource;
        if (grant.equals("authorization_code")) {
            JsonNode c = verify(f.get("code"), "code");
            if (c == null) { oauthError(ex, 400, "invalid_grant", "Code is invalid or expired"); return; }
            if (!c.path("cid").asText().equals(sha(clientId))) { oauthError(ex, 400, "invalid_grant", "Code was issued to another client"); return; }
            if (f.get("redirect_uri") != null && !f.get("redirect_uri").equals(c.path("ru").asText())) { oauthError(ex, 400, "invalid_grant", "redirect_uri doesn't match"); return; }
            String verifier = f.get("code_verifier");
            if (verifier == null || !b64(sha256(verifier)).equals(c.path("cc").asText())) { oauthError(ex, 400, "invalid_grant", "PKCE check failed"); return; }
            if (usedCodes.putIfAbsent(c.path("id").asText(), c.path("exp").asLong()) != null) { oauthError(ex, 400, "invalid_grant", "Code already used"); return; }
            usedCodes.entrySet().removeIf(e -> e.getValue() < now());
            user = c.path("u").asText();
            unblinded = c.path("ub").asBoolean();
            resource = c.path("res").asText(null);
        } else if (grant.equals("refresh_token")) {
            JsonNode r = verify(f.get("refresh_token"), "rt");
            if (r == null || !r.path("cid").asText().equals(sha(clientId))) { oauthError(ex, 400, "invalid_grant", "Refresh token is invalid or expired"); return; }
            user = r.path("u").asText();
            unblinded = r.path("ub").asBoolean() && !"trial.read".equals(f.getOrDefault("scope", "").trim());
            resource = r.path("res").asText(null);
        } else {
            oauthError(ex, 400, "unsupported_grant_type", "Use authorization_code or refresh_token"); return;
        }
        Access.User u = Access.USERS.get(user);
        if (u == null) { oauthError(ex, 400, "invalid_grant", "That user no longer exists"); return; }
        unblinded = unblinded && u.unblinded();
        long t = now();
        ObjectNode at = M.createObjectNode().put("typ", "at").put("id", randomId()).put("u", user).put("ub", unblinded).put("cid", sha(clientId)).put("exp", t + ACCESS_SECONDS);
        ObjectNode rt = M.createObjectNode().put("typ", "rt").put("id", randomId()).put("u", user).put("ub", unblinded).put("cid", sha(clientId)).put("exp", t + REFRESH_SECONDS);
        if (resource != null) { at.put("res", resource); rt.put("res", resource); }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("access_token", sign(at));
        out.put("token_type", "Bearer");
        out.put("expires_in", ACCESS_SECONDS);
        out.put("refresh_token", sign(rt));
        out.put("scope", unblinded ? SCOPE_READ + " " + SCOPE_UNBLINDED : SCOPE_READ);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Pragma", "no-cache");
        App.json(ex, 200, out);
    }

    // ------------------------------------------------------------------ helpers
    static void oauthError(HttpExchange ex, int code, String error, String description) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        App.json(ex, code, Map.of("error", error, "error_description", description));
    }

    static void redirect(HttpExchange ex, String uri, String query) throws IOException {
        ex.getResponseHeaders().set("Location", uri + (uri.contains("?") ? "&" : "?") + query);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    static void redirectError(HttpExchange ex, String uri, String state, String error, String description) throws IOException {
        redirect(ex, uri, "error=" + enc(error) + "&error_description=" + enc(description) + (state != null ? "&state=" + enc(state) : "") + "&iss=" + enc(base(ex)));
    }

    static Map<String, String> form(String s) {
        Map<String, String> m = new HashMap<>();
        for (String kv : s.split("&")) {
            if (kv.isEmpty()) continue;
            int i = kv.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
            if (!v.isEmpty()) m.putIfAbsent(k, v);
        }
        return m;
    }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    static byte[] sha256(String s) {
        try { return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String sha(String s) { return b64(sha256(s == null ? "" : s)).substring(0, 22); }

    static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
