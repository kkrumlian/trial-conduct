package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/**
 * Who may use the app and what they may see. Users are either blinded or unblinded:
 * <ul>
 *   <li>Blinded users don't get the tools that show treatment assignment (subject_dosing, drug_accountability,
 *       and read_query, which could query anything), and arm assignment is removed from the other tools' results
 *       and from the subject graph.</li>
 *   <li>Unblinded users get everything.</li>
 * </ul>
 * The same rules apply to the chat page, the /mcp endpoint and the tool test endpoint, so Tools itself stays
 * identical to the Python MCP server (parity is checked on the unfiltered tools).
 */
final class Access {
    private Access() { }

    /** The person (or token) behind a request. {@code via} says how they signed in: session, basic, oauth, token or open. */
    record Principal(String user, boolean unblinded, String via) {
        String role() { return unblinded ? "unblinded" : "blinded"; }
    }

    record User(String name, String password, boolean unblinded) { }

    /** Tools that show which treatment a subject gets, or (read_query) could be used to look it up. */
    static final Set<String> UNBLINDING_TOOLS = Set.of("subject_dosing", "drug_accountability", "read_query");

    /** Rules whose finding text names an arm, a product or a planned dose, so it would unblind. */
    static final Set<String> UNBLINDING_RULES = Set.of("visit-wrong-arm", "dose-wrong-product", "dose-error-no-deviation",
            "dose-above-planned", "dose-reduction-unexplained", "dose-unit-differs", "kit-wrong-product");

    static final String HIDDEN = "(hidden: needs unblinded access)";

    // ------------------------------------------------------------------ users
    static final Map<String, User> USERS = loadUsers();

    /**
     * APP_USER / APP_PASSWORD is the first user (role APP_USER_ROLE, default unblinded, as before roles existed).
     * APP_USERS_FILE adds more, one per line: {@code username role password} (role is blinded or unblinded; the
     * password is the rest of the line; blank lines and lines starting with # are skipped).
     */
    static Map<String, User> loadUsers() {
        Map<String, User> users = new LinkedHashMap<>();
        String pw = App.env("APP_PASSWORD", "");
        if (!pw.isBlank()) users.put(App.env("APP_USER", "admin"), new User(App.env("APP_USER", "admin"), pw, role(App.env("APP_USER_ROLE", "unblinded"), "APP_USER_ROLE")));
        String file = App.env("APP_USERS_FILE", "");
        if (!file.isBlank()) {
            try {
                int n = 0;
                for (String line : Files.readAllLines(Path.of(file), StandardCharsets.UTF_8)) {
                    n++;
                    String l = line.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    String[] p = l.split("\\s+", 3);
                    if (p.length < 3) throw new IllegalArgumentException(file + " line " + n + ": expected 'username role password'");
                    users.put(p[0], new User(p[0], p[2], role(p[1], file + " line " + n)));
                }
            } catch (IOException e) {
                throw new IllegalStateException("Can't read APP_USERS_FILE " + file + ": " + e.getMessage(), e);
            }
        }
        return Collections.unmodifiableMap(users);
    }

    private static boolean role(String r, String where) {
        return switch (r.trim().toLowerCase()) {
            case "unblinded" -> true;
            case "blinded" -> false;
            default -> throw new IllegalArgumentException(where + ": role must be 'blinded' or 'unblinded', not '" + r + "'");
        };
    }

    static boolean signInRequired() { return !USERS.isEmpty(); }

    /** The user with this name and password, or null. Compares in constant time. */
    static User check(String name, String password) {
        User u = USERS.get(name);
        boolean ok = u != null && eq(u.password(), password);
        if (u == null) eq(password, password);  // keep the timing similar for unknown names
        return ok ? u : null;
    }

    static boolean eq(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ tools
    static ArrayNode definitions(Tools tools, boolean unblinded) {
        ArrayNode all = tools.definitions();
        if (unblinded) return all;
        ArrayNode out = all.arrayNode();
        for (JsonNode d : all) if (!UNBLINDING_TOOLS.contains(d.path("function").path("name").asText())) out.add(d);
        return out;
    }

    /** Runs a tool as {@code p}: refuses the unblinding tools for blinded users and removes arm assignment from results. */
    static Map<String, Object> call(Tools tools, String name, Map<String, Object> args, Principal p) {
        if (!p.unblinded() && UNBLINDING_TOOLS.contains(name))
            return new LinkedHashMap<>(Map.of("error", "'" + name + "' shows treatment assignment, so it needs unblinded access. "
                    + "You are signed in with blinded access; ask whoever runs Trial Conduct if you need unblinded access."));
        Map<String, Object> r = tools.call(name, args == null ? new HashMap<>() : args);
        if (!p.unblinded()) redact(name, r);
        return r;
    }

    @SuppressWarnings("unchecked")
    static void redact(String name, Map<String, Object> r) {
        switch (name) {
            case "subject_timeline" -> {
                if (r.get("subject") instanceof Map<?, ?> head) ((Map<String, Object>) head).computeIfPresent("arm", (k, v) -> "blinded");
                blindRows(r.get("adverseEvents"));
            }
            case "adverse_events" -> {
                blindRows(r.get("events"));
                if (r.containsKey("byArm")) r.put("byArm", "blinded");
            }
            case "run_rule_checks" -> {
                if (r.get("problems") instanceof Map<?, ?> problems)
                    for (var e : problems.entrySet()) {
                        if (!UNBLINDING_RULES.contains(String.valueOf(e.getKey())) || !(e.getValue() instanceof Map<?, ?> rule)) continue;
                        if (rule.get("examples") instanceof List<?> ex)
                            for (Object x : ex) if (x instanceof Map<?, ?> m) ((Map<String, Object>) m).put("detail", HIDDEN);
                    }
            }
            default -> { }
        }
    }

    @SuppressWarnings("unchecked")
    private static void blindRows(Object rows) {
        if (rows instanceof List<?> list)
            for (Object x : list) if (x instanceof Map<?, ?> m) ((Map<String, Object>) m).computeIfPresent("arm", (k, v) -> "blinded");
    }

    /** The subject graph without arm nodes, arm relationships or the visit-wrong-arm finding. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> redactGraph(Map<String, Object> g) {
        if (!(g.get("nodes") instanceof List<?> nodes)) return g;
        Set<Object> gone = new HashSet<>();
        List<Object> keep = new ArrayList<>();
        for (Object n : nodes) {
            if (n instanceof Map<?, ?> m && "Arm".equals(m.get("type"))) gone.add(m.get("id"));
            else keep.add(n);
        }
        Map<String, Object> out = new LinkedHashMap<>(g);
        out.put("nodes", keep);
        if (g.get("edges") instanceof List<?> edges)
            out.put("edges", edges.stream().filter(e -> !(e instanceof Map<?, ?> m) || !(gone.contains(m.get("source")) || gone.contains(m.get("target"))
                    || "ASSIGNED_ARM".equals(m.get("type")) || "FOR_ARM".equals(m.get("type")))).toList());
        if (g.get("findings") instanceof List<?> f)
            out.put("findings", f.stream().filter(x -> !(x instanceof Map<?, ?> m) || !UNBLINDING_RULES.contains(String.valueOf(m.get("rule")))).toList());
        out.put("blinded", true);
        return out;
    }

    /** Added to the model's instructions for blinded users. */
    static final String BLINDED_NOTE = """
            This user has BLINDED access. Treatment assignment is hidden: arms show as "blinded", and subject_dosing,
            drug_accountability and read_query are not available. Never try to work out which treatment or arm a subject is on
            (for example from doses, kits, products or arm-specific visits), and say that dosing and drug accountability
            questions need unblinded access.""";
}
