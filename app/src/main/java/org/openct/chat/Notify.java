package org.openct.chat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

/**
 * Push notifications through ntfy (https://ntfy.sh) when someone signs in as the public demo user.
 *
 * <ul>
 *   <li>NTFY_TOPIC: the topic to publish to. Unset (the default) turns notifications off. Anyone who knows a topic on
 *       the public ntfy.sh server can read it, so use a long random name and keep it out of the repository.</li>
 *   <li>NTFY_URL: the ntfy server (default https://ntfy.sh).</li>
 *   <li>NTFY_TOKEN: optional access token, for a protected topic or a self-hosted server.</li>
 *   <li>NTFY_REPEAT_MINUTES: at most one notification per address in this many minutes (default 10; 0 = every sign-in).</li>
 * </ul>
 * Sending has short timeouts and never fails a sign-in; the sign-in waits for it at most 2 seconds (see awaitBriefly).
 */
final class Notify {
    private Notify() { }

    static final String TOPIC = App.env("NTFY_TOPIC", "");
    static final String URL = App.env("NTFY_URL", "https://ntfy.sh").replaceAll("/+$", "");
    static final String TOKEN = App.env("NTFY_TOKEN", "");
    static final long REPEAT_SECONDS = Long.parseLong(App.env("NTFY_REPEAT_MINUTES", "10")) * 60;
    static final ZoneId ZONE = ZoneId.of(App.env("NTFY_TIMEZONE", App.env("CT_TIMEZONE", "America/New_York")));

    private static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final Map<String, Long> lastSent = new ConcurrentHashMap<>();

    static boolean enabled() { return !TOPIC.isBlank(); }

    /**
     * A visitor signed in as the demo user. {@code forwardedFor} is the raw X-Forwarded-For header (may be null).
     * Returns the request's future so a test can wait for it; callers ignore it.
     */
    static CompletableFuture<Integer> demoSignIn(String ip, String forwardedFor, String userAgent) {
        if (!enabled()) return CompletableFuture.completedFuture(0);
        long now = Instant.now().getEpochSecond();
        if (REPEAT_SECONDS > 0) {
            Long prev = lastSent.get(ip);
            if (prev != null && now - prev < REPEAT_SECONDS) return CompletableFuture.completedFuture(0);
            lastSent.put(ip, now);
            if (lastSent.size() > 5000) lastSent.entrySet().removeIf(e -> now - e.getValue() >= REPEAT_SECONDS);
        }
        StringBuilder body = new StringBuilder()
                .append("IP: ").append(ip).append('\n')
                .append("Time: ").append(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").format(Instant.now().atZone(ZONE))).append('\n')
                .append("Browser: ").append(userAgent == null || userAgent.isBlank() ? "(none)" : clip(userAgent, 300));
        if (forwardedFor != null && forwardedFor.contains(",")) body.append("\nX-Forwarded-For: ").append(clip(forwardedFor, 200));
        return send("Demo sign-in from " + ip, body.toString(), "https://ipinfo.io/" + ip, "bust_in_silhouette");
    }

    /** Publishes one message; completes with the HTTP status (or -1 on error) and never throws. */
    static CompletableFuture<Integer> send(String title, String message, String click, String tags) {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(URL + "/" + TOPIC))
                .timeout(Duration.ofSeconds(5))
                .header("Title", ascii(title))
                .header("Tags", tags)
                .POST(HttpRequest.BodyPublishers.ofString(message, StandardCharsets.UTF_8));
        if (click != null) rb.header("Click", click);
        if (!TOKEN.isBlank()) rb.header("Authorization", "Bearer " + TOKEN);
        return http.sendAsync(rb.build(), HttpResponse.BodyHandlers.discarding())
                .thenApply(r -> {
                    if (r.statusCode() >= 300) App.log("ntfy: HTTP " + r.statusCode());
                    return r.statusCode();
                })
                .exceptionally(e -> { App.log("ntfy: " + e); return -1; });
    }

    /**
     * Waits up to 2 seconds for a send. Hosts that allocate CPU only while a request is open (Cloud Run) starve work left
     * running after the response, so the caller holds its response this long at most; a slow ntfy is then left behind.
     */
    static void awaitBriefly(CompletableFuture<Integer> f) {
        try { f.get(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (Exception e) { App.log("ntfy: not sent within 2 s, continuing"); }
    }

    private static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "…"; }

    /** HTTP header values must be plain ASCII without line breaks. */
    private static String ascii(String s) { return s.replaceAll("[^\\x20-\\x7E]", "?"); }
}
