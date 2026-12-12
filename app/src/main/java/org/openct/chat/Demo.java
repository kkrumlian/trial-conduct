package org.openct.chat;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A public demo on a host that scales to zero (Cloud Run): a shared demo user, a "starting up" page while the
 * graph loads after a cold start, and daily caps on chat questions so a public demo can't run up the OpenAI bill.
 *
 * <ul>
 *   <li>DEMO_USER / DEMO_PASSWORD: a shared user in the default tenant, role unblinded, not an admin.</li>
 *   <li>DEMO_OPEN=true: the sign-in page offers "Continue as demo user", no password needed (DEMO_USER must be set).</li>
 *   <li>DEMO_WHATIF=true (default): the demo user may run Amendment What-If (each run is a throwaway sandbox).</li>
 *   <li>CHAT_DAILY_LIMIT: chat questions per UTC day for the whole app (0 = no limit).</li>
 *   <li>CHAT_DAILY_LIMIT_PER_IP: chat questions per UTC day from one address (0 = no limit).</li>
 * </ul>
 * The counters live in memory: a restart (or a scale-to-zero) resets them, so keep CHAT_DAILY_LIMIT modest
 * and set a spending limit in the OpenAI dashboard as the hard stop.
 */
final class Demo {
    private Demo() { }

    static final String USER = App.env("DEMO_USER", "");
    static final String PASSWORD = App.env("DEMO_PASSWORD", "");
    static final boolean OPEN = Boolean.parseBoolean(App.env("DEMO_OPEN", "false")) && !USER.isBlank();
    static final boolean WHATIF = Boolean.parseBoolean(App.env("DEMO_WHATIF", "true"));
    static final int DAILY_LIMIT = Integer.parseInt(App.env("CHAT_DAILY_LIMIT", "0"));
    static final int DAILY_LIMIT_PER_IP = Integer.parseInt(App.env("CHAT_DAILY_LIMIT_PER_IP", "0"));

    static boolean enabled() { return !USER.isBlank(); }

    static boolean isDemoUser(Access.Principal p) { return enabled() && p != null && USER.equals(p.user()); }

    /** The demo user, if configured (DEMO_OPEN alone needs no password: a random one nobody knows is set). */
    static Access.User user() {
        if (!enabled()) return null;
        String pw = PASSWORD.isBlank() ? java.util.UUID.randomUUID().toString() : PASSWORD;
        return new Access.User(USER, pw, true, false, Tenant.DEFAULT_ID);
    }

    // ------------------------------------------------------------------ daily chat caps
    private static LocalDate day = LocalDate.now(ZoneOffset.UTC);
    private static final AtomicInteger total = new AtomicInteger();
    private static final Map<String, AtomicInteger> perIp = new ConcurrentHashMap<>();

    private static synchronized void roll() {
        LocalDate now = LocalDate.now(ZoneOffset.UTC);
        if (!now.equals(day)) { day = now; total.set(0); perIp.clear(); }
    }

    /** Counts one chat question; returns null if allowed, else the message to show. */
    static synchronized String takeQuestion(String ip) {
        roll();
        if (DAILY_LIMIT > 0 && total.get() >= DAILY_LIMIT)
            return "This demo has used today's chat questions (" + DAILY_LIMIT + "). The Graph, study files and findings still work; chat resets at midnight UTC.";
        AtomicInteger mine = perIp.computeIfAbsent(ip, k -> new AtomicInteger());
        if (DAILY_LIMIT_PER_IP > 0 && mine.get() >= DAILY_LIMIT_PER_IP)
            return "You've asked today's " + DAILY_LIMIT_PER_IP + " demo questions. Chat resets at midnight UTC; the Graph and findings still work.";
        total.incrementAndGet();
        mine.incrementAndGet();
        return null;
    }

    static Map<String, Object> usage() {
        roll();
        return Map.of("used", total.get(), "limit", DAILY_LIMIT, "perIpLimit", DAILY_LIMIT_PER_IP);
    }

    // ------------------------------------------------------------------ cold start
    /** True while the default tenant is still loading after a start: pages get the "starting up" screen instead. */
    static boolean warming() {
        Tenant d = Tenant.defaultTenant();
        Object phase = d.status.get("phase");
        return !d.ready() && !"error".equals(phase);
    }

    /** Serves the "starting up" page (open to everyone: it shows no data). */
    static void startingPage(HttpExchange ex) throws IOException {
        try (InputStream in = App.class.getResourceAsStream("/static/starting.html")) {
            byte[] b = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream o = ex.getResponseBody()) { o.write(b); }
        }
    }

    /**
     * GET /api/ready: 200 once the default tenant has loaded, else 503. With ?wait=N (seconds, at most 30) it holds the
     * request until then. On Cloud Run that matters: CPU is only given while a request is open, so the starting page
     * keeps one open and the load runs at full speed.
     */
    static void ready(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");   // the project site polls this before redirecting
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        int wait = 0;
        try { String w = App.param(ex, "wait"); if (w != null) wait = Math.max(0, Math.min(30, Integer.parseInt(w))); } catch (NumberFormatException ignored) { }
        long until = System.currentTimeMillis() + wait * 1000L;
        Tenant d = Tenant.defaultTenant();
        while (!d.ready() && !"error".equals(d.status.get("phase")) && System.currentTimeMillis() < until) {
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        boolean ok = d.ready();
        Object detail = d.status.get("detail");
        App.json(ex, ok ? 200 : 503, App.mapOf("ready", ok, "phase", d.status.get("phase"), "detail", detail == null ? "" : detail));
    }
}
