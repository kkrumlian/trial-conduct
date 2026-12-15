package org.openct.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Amendment What-If: runs a draft protocol amendment (a design delta, core/amendments/delta.schema.json) against a
 * study's own data in a sandbox database and reports what would change. The live graph and its findings are never
 * written to.
 * <p>
 * A run: the importer (import_study.py --amend, which uses core/loaders/amend.py) turns the delta into a delta bundle;
 * a scratch embedded ArcadeDB under the tenant's folder is loaded with the study's bundle and the rules run (baseline);
 * the delta bundle is loaded and visits on or after the effective date are re-pointed at the new version (forward),
 * the rules run again and the impact queries (core/amendments/impact.cypher) project re-consent and workload; then the
 * window changes are written onto earlier versions (hindsight) and the rules run a third time. Findings are compared by
 * rule and focus, the same identity the findings store keys on. The scratch database is deleted afterwards.
 * <p>
 * Amendments are not retroactive, so the result keeps two lenses apart: forward (what the decision costs: new findings,
 * re-consent, procedures) and hindsight (findings the change would have avoided, evidence for it, never a claim that
 * live findings close).
 * <p>
 * {@code WHATIF_ENABLED=false} turns the feature off. One run at a time per tenant.
 */
final class WhatIf {
    private WhatIf() { }

    static final boolean ENABLED = Boolean.parseBoolean(App.env("WHATIF_ENABLED", "true"));
    private static final Map<String, ReentrantLock> RUNNING = new ConcurrentHashMap<>();
    /** What the tenant's running what-if is doing now, for the page to show while it waits: {stage, step, steps, startedAt}. */
    private static final Map<String, Map<String, Object>> PROGRESS = new ConcurrentHashMap<>();
    static final List<String> STAGES = List.of("Building the amendment", "Copying the study into a sandbox", "Running the rules on the study as it is",
            "Applying the amendment and running the rules again", "Running the rules as if the new windows had always applied", "Comparing the results");
    static final List<String> LENSES = List.of("forwardNew", "forwardClosed", "avoided", "hindsightNew");

    // ------------------------------------------------------------------ the sandbox run
    interface BundleSource { InputStream open() throws IOException; }

    /**
     * Runs one delta against one study bundle in a scratch database under {@code work}, which is deleted afterwards
     * unless {@code keep}. Returns the full result (see {@link #summary} for the comparable part).
     */
    static Map<String, Object> simulate(BundleSource studyBundle, Map<String, Object> delta, LocalDate asOf, Path work,
                                        boolean keep, Consumer<String> log) throws Exception {
        return simulate(studyBundle, delta, asOf, work, keep, log, i -> { });
    }

    /** As above; {@code onStep} is told the index in {@link #STAGES} of each step as it starts. */
    static Map<String, Object> simulate(BundleSource studyBundle, Map<String, Object> delta, LocalDate asOf, Path work,
                                        boolean keep, Consumer<String> log, java.util.function.IntConsumer onStep) throws Exception {
        long t0 = System.nanoTime();
        Map<String, Object> secs = new LinkedHashMap<>();
        Files.createDirectories(work);
        Path base = work.resolve("study.json.gz"), deltaFile = work.resolve("delta.json"), deltaBundle = work.resolve("delta-bundle.json.gz"),
                report = work.resolve("report.json"), logFile = work.resolve("importer.log");
        try (InputStream in = studyBundle.open()) { Files.copy(in, base, StandardCopyOption.REPLACE_EXISTING); }
        App.M.writerWithDefaultPrettyPrinter().writeValue(deltaFile.toFile(), delta);
        String sid = String.valueOf(delta.get("studyId"));
        EmbeddedDb db = null;
        try {
            // 1. the delta bundle, from the importer
            onStep.accept(0);
            List<String> cmd = List.of(Imports.PYTHON, Imports.importer().toString(), "--core", Imports.coreDir().toString(),
                    "--amend", deltaFile.toString(), "--base", base.toString(), "--out", deltaBundle.toString(), "--report", report.toString());
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(logFile.toFile());
            pb.environment().put("PYTHONHASHSEED", "0");
            Process proc;
            try {
                proc = pb.start();
            } catch (IOException e) {
                throw new Imports.UserError(500, "Can't start the importer (" + Imports.PYTHON + "): " + e.getMessage());
            }
            if (!proc.waitFor(Imports.TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new Imports.UserError(504, "Building the amendment took longer than " + Imports.TIMEOUT_SECONDS + " s and was stopped.");
            }
            if (!Files.exists(report)) throw new Imports.UserError(500, "The importer stopped without a report: " + tail(logFile));
            Map<String, Object> rep = App.M.readValue(report.toFile(), new TypeReference<LinkedHashMap<String, Object>>() { });
            if (!Boolean.TRUE.equals(rep.get("ok"))) throw new Imports.UserError(400, "The amendment can't be applied: " + rep.get("error"));
            @SuppressWarnings("unchecked") Map<String, Object> amendment = (Map<String, Object>) rep.get("amendment");
            secs.put("delta", secs(t0));

            // 2. baseline: the study as it is
            onStep.accept(1);
            long t1 = System.nanoTime();
            db = new EmbeddedDb(work.resolve("graph"));
            try (InputStream in = Files.newInputStream(base)) { BundleLoader.load(db, in, log); }
            secs.put("load", secs(t1));
            Tools tools = new Tools(db, asOf);
            List<String> studies = tools.studyIds();
            if (!studies.contains(sid)) throw new Imports.UserError(400, "Study " + sid + " is not in its bundle");
            onStep.accept(2);
            long t2 = System.nanoTime();
            Map<String, Map<String, Tools.Hit>> baseline = baseline(tools, sid, studies, base, asOf);   // cached per bundle, study and date
            secs.put("rulesBaseline", secs(t2));

            // 3. forward: the new version, with visits on or after its effective date bound to it
            onStep.accept(3);
            JsonNode db2;
            try (InputStream in = new GZIPInputStream(Files.newInputStream(deltaBundle))) { db2 = App.M.readTree(in); }
            try (InputStream in = Files.newInputStream(deltaBundle)) { BundleLoader.load(db, in, log); }
            stage(db, db2.path("amendment").path("forward"));
            long t3 = System.nanoTime();
            Map<String, Map<String, Tools.Hit>> forward = hits(tools, sid, studies);
            secs.put("rulesForward", secs(t3));
            String newKey = "PV|" + sid + "|" + amendment.get("newVersion"), baseKey = "PV|" + sid + "|" + amendment.get("baseVersion");
            LocalDate effective = LocalDate.parse(String.valueOf(amendment.get("effectiveFrom")));
            Map<String, Object> params = new HashMap<>(Map.of("study", sid, "version", newKey, "base", baseKey, "asOf", asOf, "effective", effective));
            Map<String, String> imp = impactQueries();
            List<Map<String, Object>> reconsent = db.read(imp.get("reconsent"), params);
            List<Map<String, Object>> workload = db.read(imp.get("workload"), params);
            Map<String, String> siteOf = new HashMap<>();
            for (var r : db.read("MATCH (s:StudySubject {studyId: $s}) OPTIONAL MATCH (s)-[:ENROLLED_AT]->(x:Site) RETURN s.studyId + '|' + s.subjectKey AS k, x.siteId AS site",
                    Map.of("s", sid)))
                siteOf.put(String.valueOf(r.get("k")), r.get("site") == null ? null : String.valueOf(r.get("site")));

            // 4. hindsight: the window changes as if they had always applied
            onStep.accept(4);
            stage(db, db2.path("amendment").path("hindsight"));
            long t4 = System.nanoTime();
            Map<String, Map<String, Tools.Hit>> hindsight = hits(tools, sid, studies);
            secs.put("rulesHindsight", secs(t4));

            onStep.accept(5);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("study", sid);
            out.put("asOf", asOf.toString());
            out.put("effectiveFrom", effective.toString());
            out.put("baseVersion", amendment.get("baseVersion"));
            out.put("newVersion", amendment.get("newVersion"));
            out.put("delta", delta);
            out.put("amendment", amendment);
            Map<String, Map<String, List<String>>> findings = new LinkedHashMap<>();
            findings.put("forwardNew", diff(forward, baseline));
            findings.put("forwardClosed", diff(baseline, forward));
            findings.put("avoided", diff(baseline, hindsight));
            findings.put("hindsightNew", diff(hindsight, baseline));
            out.put("findings", findings);
            List<Map<String, Object>> rows = new ArrayList<>();
            Map<String, String> titles = Tools.ruleTitles();
            for (String lens : LENSES)
                for (var e : findings.get(lens).entrySet())
                    for (String focus : e.getValue()) {
                        Tools.Hit h = (lens.equals("forwardNew") ? forward : lens.equals("hindsightNew") ? hindsight : baseline).get(e.getKey()).get(focus);
                        String subject = Findings.subjectOf(focus, h.evidence(), studies);
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("lens", lens);
                        row.put("rule", e.getKey());
                        row.put("title", titles.getOrDefault(e.getKey(), e.getKey()));
                        row.put("severity", h.severity());
                        row.put("focus", focus);
                        row.put("detail", h.detail());
                        row.put("subject", subject);
                        row.put("site", subject == null ? null : siteOf.get(subject));
                        rows.add(row);
                    }
            out.put("findingRows", rows);
            out.put("reconsent", reconsent);
            out.put("workload", workload);
            out.put("seconds", secs);
            secs.put("total", secs(t0));
            log.accept("what-if " + sid + " " + amendment.get("newVersion") + ": " + count(findings.get("forwardNew")) + " new, "
                    + count(findings.get("avoided")) + " avoided, " + reconsent.size() + " to re-consent in " + secs.get("total") + " s");
            return out;
        } finally {
            if (db != null) db.close();
            if (!keep) deleteTree(work);
        }
    }

    /** The study's rule hits before the amendment, by bundle content, study and as-of date: the same for every run on them. */
    private static final Map<String, Map<String, Map<String, Tools.Hit>>> BASELINES = new ConcurrentHashMap<>();

    private static Map<String, Map<String, Tools.Hit>> baseline(Tools tools, String sid, List<String> studies, Path bundle, LocalDate asOf) throws IOException {
        String key;
        try (InputStream in = Files.newInputStream(bundle)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            key = HexFormat.of().formatHex(md.digest()) + "|" + sid + "|" + asOf;
        } catch (java.security.NoSuchAlgorithmException e) {
            return hits(tools, sid, studies);
        }
        Map<String, Map<String, Tools.Hit>> b = BASELINES.get(key);
        if (b == null) {
            b = hits(tools, sid, studies);
            if (BASELINES.size() > 50) BASELINES.clear();   // a handful of bundles and dates in practice
            BASELINES.put(key, b);
        }
        return b;
    }

    /** Every rule's hits that belong to the study, by rule then focus (one hit per problem, like the findings store). */
    private static Map<String, Map<String, Tools.Hit>> hits(Tools tools, String sid, List<String> studies) {
        Map<String, Map<String, Tools.Hit>> out = new TreeMap<>();
        for (Tools.Hit h : tools.ruleHits(null)) {
            if (h.focus() == null || !sid.equals(Findings.studyOf(h.focus(), h.evidence(), studies))) continue;
            out.computeIfAbsent(h.rule(), r -> new TreeMap<>()).putIfAbsent(h.focus(), h);
        }
        return out;
    }

    /** Keys in a and not in b, by rule (rules with none left out), sorted. */
    private static Map<String, List<String>> diff(Map<String, Map<String, Tools.Hit>> a, Map<String, Map<String, Tools.Hit>> b) {
        Map<String, List<String>> out = new TreeMap<>();
        for (var e : a.entrySet()) {
            List<String> x = new ArrayList<>();
            for (String f : e.getValue().keySet()) if (!b.getOrDefault(e.getKey(), Map.of()).containsKey(f)) x.add(f);
            if (!x.isEmpty()) out.put(e.getKey(), x);
        }
        return out;
    }

    private static void stage(Db db, JsonNode st) {
        if (st.isMissingNode() || !st.path("rows").isArray() || st.path("rows").isEmpty()) return;
        @SuppressWarnings("unchecked") List<Object> rows = (List<Object>) BundleLoader.decode(st.get("rows"));
        for (int i = 0; i < rows.size(); i += 2000)
            db.write(st.get("cypher").asText(), Map.of("rows", rows.subList(i, Math.min(rows.size(), i + 2000))));
    }

    private static volatile Map<String, String> impact;

    /** The named queries in core/amendments/impact.cypher (packaged into the jar). */
    static Map<String, String> impactQueries() {
        if (impact == null) {
            String text;
            try (InputStream in = WhatIf.class.getResourceAsStream("/amendments/impact.cypher")) {
                if (in == null) throw new IllegalStateException("missing resource /amendments/impact.cypher");
                text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            Map<String, String> m = new LinkedHashMap<>();
            for (String part : text.split(";\\s*\\n")) {
                Matcher x = Pattern.compile("^// ([a-z0-9-]+): .*$", Pattern.MULTILINE).matcher(part);
                StringBuilder body = new StringBuilder();
                for (String l : part.split("\n")) if (!l.startsWith("//")) body.append(l).append('\n');
                if (x.find() && body.toString().contains("MATCH")) m.put(x.group(1), body.toString().strip());
            }
            impact = m;
        }
        return impact;
    }

    // ------------------------------------------------------------------ the comparable result
    /** The part of a result the planted tests compare: findings per lens, re-consent per site, procedures per site. */
    static Map<String, Object> summary(Map<String, Object> r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("findings", r.get("findings"));
        Map<String, Integer> bySite = new TreeMap<>();
        for (var x : rows(r.get("reconsent"))) bySite.merge(String.valueOf(x.get("site")), 1, Integer::sum);
        out.put("reconsent", bySite);
        Map<String, Map<String, Long>> proc = new TreeMap<>();
        for (var x : rows(r.get("workload")))
            proc.computeIfAbsent(String.valueOf(x.get("site")), s -> new LinkedHashMap<>(Map.of("old", 0L, "new", 0L)))
                    .merge(String.valueOf(x.get("version")), ((Number) x.get("procedures")).longValue(), Long::sum);
        out.put("procedures", proc);
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Object o) { return o instanceof List<?> l ? (List<Map<String, Object>>) l : List.of(); }

    private static int count(Map<String, List<String>> m) { return m.values().stream().mapToInt(List::size).sum(); }

    private static double secs(long since) { return Math.round((System.nanoTime() - since) / 1e8) / 10.0; }

    static String tail(Path log) {
        try {
            List<String> l = Files.readAllLines(log);
            return String.join("\n", l.subList(Math.max(0, l.size() - 8), l.size()));
        } catch (IOException e) {
            return "(no log)";
        }
    }

    static void deleteTree(Path p) {
        if (!Files.exists(p)) return;
        try (var w = Files.walk(p)) {
            w.sorted(Comparator.reverseOrder()).forEach(x -> { try { Files.delete(x); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }

    private static volatile String coreCommit;

    /** The core commit the rules and amend.py come from: CT_CORE_COMMIT, else git in the core folder, else "unknown". */
    static String coreCommit() {
        if (coreCommit == null) {
            String c = App.env("CT_CORE_COMMIT", "");
            if (c.isBlank()) {
                try {
                    Process p = new ProcessBuilder("git", "-C", Imports.coreDir().toString(), "rev-parse", "--short=12", "HEAD").redirectErrorStream(true).start();
                    String s = new String(p.getInputStream().readAllBytes()).strip();
                    if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 && s.matches("[0-9a-f]{7,40}")) c = s;
                } catch (Exception ignored) { }
            }
            coreCommit = c.isBlank() ? "unknown" : c;
        }
        return coreCommit;
    }

    // ------------------------------------------------------------------ a tenant's run
    /**
     * Who may run a what-if: admins (see the PRD's open question on roles), and the demo user unless DEMO_WHATIF=false
     * (a run replays the study in a throwaway sandbox). Anyone who sees the study may view a saved one.
     */
    static boolean mayRun(Access.Principal p) { return p.admin() || (Demo.WHATIF && Demo.isDemoUser(p)); }

    /** Runs a delta against one of the tenant's studies, as of the date its findings are evaluated as of. */
    static Map<String, Object> run(Tenant t, Map<String, Object> delta, Access.Principal p) throws Exception {
        if (!ENABLED) throw new Imports.UserError(404, "Amendment What-If is turned off (WHATIF_ENABLED=false).");
        if (!mayRun(p)) throw new Imports.UserError(403, "Only an admin can run a what-if.");
        if (delta == null || delta.get("studyId") == null) throw new Imports.UserError(400, "Give a delta with a studyId.");
        String sid = String.valueOf(delta.get("studyId"));
        Map<String, Object> entry = t.studies().stream().filter(e -> sid.equals(e.get("studyId"))).findFirst().orElse(null);
        if (entry == null) throw new Imports.UserError(404, "Study " + sid + " is not in this tenant.");
        Object bundle = entry.get("bundle");
        if (bundle == null) throw new Imports.UserError(409, "Study " + sid + " was loaded outside the app, so it has no bundle to replay.");
        ReentrantLock lock = RUNNING.computeIfAbsent(t.id, k -> new ReentrantLock());
        if (!lock.tryLock()) throw new Imports.UserError(409, "A what-if is already running for this tenant; try again when it finishes.");
        try {
            String id = newId();
            Path work = t.dir.resolve("whatif").resolve(id);
            BundleSource src = Tenant.STARTUP_BUNDLE.equals(bundle) ? t::startupBundle : () -> Files.newInputStream(Path.of(String.valueOf(bundle)));
            String started = Instant.now().toString();
            Map<String, Object> r = simulate(src, delta, t.asOf(sid), work, false, App::log,
                    i -> PROGRESS.put(t.id, Map.of("stage", STAGES.get(i), "step", i + 1, "steps", STAGES.size(), "startedAt", started, "study", sid)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("ranBy", p.user());
            out.put("ranAt", Instant.now().toString());
            out.put("coreCommit", coreCommit());
            out.putAll(r);
            save(t, out);
            return out;
        } finally {
            PROGRESS.remove(t.id);
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ saved what-ifs
    /** What-if ids: a timestamp and a random suffix, nothing that could leave the folder. */
    static String newId() { return Instant.now().toString().replaceAll("[^0-9]", "").substring(0, 14) + "-" + Integer.toHexString(Imports.RNG.nextInt(1 << 16)); }

    static boolean validId(String id) { return id != null && id.matches("[0-9]{14}-[0-9a-f]{1,8}"); }

    private static Path dir(Tenant t, String study) {
        if (study == null || !study.matches("[A-Za-z0-9._-]{1,80}")) throw new Imports.UserError(400, "Invalid study");
        return t.dir.resolve("whatifs").resolve(study);
    }

    /** Saves a run, with its delta, as-of date, core commit and author: whatifs/{study}/{id}.json in the tenant's folder. */
    static void save(Tenant t, Map<String, Object> r) throws IOException {
        Path d = dir(t, String.valueOf(r.get("study")));
        Files.createDirectories(d);
        Path f = d.resolve(r.get("id") + ".json"), tmp = d.resolve(r.get("id") + ".json.tmp");
        App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), r);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** A saved run, or null. With no study, every study of the tenant is searched. */
    static Map<String, Object> load(Tenant t, String study, String id) {
        if (!validId(id)) return null;
        List<String> studies = study != null ? List.of(study) : t.studyIds();
        for (String s : studies) {
            Path f;
            try { f = dir(t, s).resolve(id + ".json"); } catch (Imports.UserError e) { continue; }
            if (!Files.exists(f)) continue;
            try { return App.M.readValue(f.toFile(), new TypeReference<LinkedHashMap<String, Object>>() { }); }
            catch (IOException e) { throw new IllegalStateException("Can't read " + f + ": " + e.getMessage(), e); }
        }
        return null;
    }

    /** The saved runs of a study, newest first, as headlines. */
    static List<Map<String, Object>> list(Tenant t, String study, Access.Principal p) {
        Path d = dir(t, study);
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(d)) return out;
        List<Path> files;
        try (var s = Files.list(d)) { files = s.filter(x -> x.toString().endsWith(".json")).sorted(Comparator.reverseOrder()).toList(); }
        catch (IOException e) { return out; }
        for (Path f : files) {
            Map<String, Object> r = load(t, study, f.getFileName().toString().replace(".json", ""));
            if (r != null) out.add(headline(forViewer(r, p)));
        }
        return out;
    }

    /** The few fields that name a run and its result. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> headline(Map<String, Object> r) {
        Map<String, Object> h = new LinkedHashMap<>();
        for (String k : List.of("id", "study", "newVersion", "baseVersion", "effectiveFrom", "asOf", "ranBy", "ranAt", "coreCommit")) h.put(k, r.get(k));
        Object a = r.get("amendment");
        if (a instanceof Map<?, ?> am && am.get("changes") instanceof List<?> ch)
            h.put("changes", ch.stream().map(c -> String.valueOf(((Map<String, Object>) c).get("text"))).toList());
        Map<String, Map<String, List<String>>> f = (Map<String, Map<String, List<String>>>) r.get("findings");
        if (f != null) {
            h.put("newFindings", count(f.getOrDefault("forwardNew", Map.of())));
            h.put("wouldHaveAvoided", count(f.getOrDefault("avoided", Map.of())));
        }
        h.put("reconsent", rows(r.get("reconsent")).size());
        long[] proc = new long[2];
        for (var x : rows(r.get("workload"))) proc["new".equals(x.get("version")) ? 1 : 0] += ((Number) x.get("procedures")).longValue();
        h.put("procedures", Map.of("old", proc[0], "new", proc[1]));
        return h;
    }

    /** A result as {@code p} may see it: blinded users get no planned doses and no findings of unblinding rules. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> forViewer(Map<String, Object> r, Access.Principal p) {
        if (p.unblinded()) return r;
        Map<String, Object> out = App.M.convertValue(r, new TypeReference<LinkedHashMap<String, Object>>() { });
        if (out.get("delta") instanceof Map<?, ?> d && d.get("changes") instanceof List<?> ch)
            for (Object c : ch)
                if (c instanceof Map<?, ?> m && "dose".equals(m.get("type"))) {
                    ((Map<String, Object>) m).put("plannedDose", Access.HIDDEN);
                    ((Map<String, Object>) m).remove("doseUnit");
                }
        if (out.get("amendment") instanceof Map<?, ?> a && a.get("changes") instanceof List<?> ch)
            for (Object c : ch)
                if (c instanceof Map<?, ?> m && "dose".equals(m.get("type"))) ((Map<String, Object>) m).put("text", "planned dose changed " + Access.HIDDEN);
        // a finding of an unblinding rule says which subjects a dose or arm change touches, so blinded users get none of them
        if (out.get("findingRows") instanceof List<?> l) l.removeIf(row -> row instanceof Map<?, ?> m && Access.UNBLINDING_RULES.contains(String.valueOf(m.get("rule"))));
        if (out.get("findings") instanceof Map<?, ?> f)
            for (Object lens : f.values()) if (lens instanceof Map<?, ?> m) m.keySet().removeIf(Access.UNBLINDING_RULES::contains);
        out.put("blinded", true);
        return out;
    }

    // ------------------------------------------------------------------ HTTP
    /**
     * POST /api/whatif with a delta (or {"delta": ...}): runs it, saves it and returns the result with its impact panel.
     * GET /api/whatif?study=ID lists a study's saved runs; GET /api/whatif/{id} returns one.
     */
    static void handle(HttpExchange ex) throws IOException {
        Access.Principal p = App.principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        try {
            if (!ENABLED) { App.json(ex, 404, Map.of("error", "Amendment What-If is turned off.")); return; }
            if (!t.ready()) { App.json(ex, 503, Map.of("error", "The database is still loading.")); return; }
            String[] parts = ex.getRequestURI().getPath().replaceAll("/+$", "").split("/");   // "", api, whatif, {id}
            if ("GET".equals(ex.getRequestMethod())) {
                if (parts.length == 4 && parts[3].equals("progress")) {   // GET /api/whatif/progress: the running what-if's step, if any
                    Map<String, Object> pr = mayRun(p) ? PROGRESS.get(t.id) : null;
                    App.json(ex, 200, pr == null ? Map.of("running", false) : Map.of("running", true, "progress", pr));
                    return;
                }
                if (parts.length > 3) {
                    Map<String, Object> r = load(t, null, parts[3]);
                    if (r == null) { App.json(ex, 404, Map.of("error", "No such what-if")); return; }
                    App.json(ex, 200, forViewer(r, p));
                } else {
                    String q = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
                    String study = null;
                    for (String kv : q.split("&")) if (kv.startsWith("study=")) study = java.net.URLDecoder.decode(kv.substring(6), java.nio.charset.StandardCharsets.UTF_8);
                    if (study == null) study = t.studyFor(Map.of());
                    App.json(ex, 200, Map.of("study", study, "whatifs", list(t, study, p), "mayRun", mayRun(p)));
                }
                return;
            }
            if (!"POST".equals(ex.getRequestMethod())) { App.json(ex, 405, Map.of("error", "POST a delta")); return; }
            JsonNode body = App.M.readTree(ex.getRequestBody());
            JsonNode d = body.has("delta") ? body.get("delta") : body;
            Map<String, Object> delta = App.M.convertValue(d, new TypeReference<LinkedHashMap<String, Object>>() { });
            Map<String, Object> r = run(t, delta, p);
            Views.Panel panel = WhatIfViews.impact(t, p, Map.of("study", r.get("study"), "whatif", r.get("id")));
            Map<String, Object> out = new LinkedHashMap<>(forViewer(r, p));
            if (panel.ok()) out.put("panel", Views.panelJson(panel));
            App.json(ex, 200, out);
        } catch (Imports.UserError e) {
            App.json(ex, e.status, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            App.log("what-if failed: " + e);
            App.json(ex, 500, Map.of("error", "The what-if failed: " + e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ the planted tests
    /**
     * Runs the planted deltas (core/amendments/planted) through this sandbox and compares each result with the
     * planted file's expect block, which core/amendments/verify_amend.py checks on an ArcadeDB server.
     * Usage: java -cp ... org.openct.chat.WhatIf --check [planted dir] --bundle ct-graph.json.gz
     */
    public static void main(String[] args) throws Exception {
        Path dir = Imports.coreDir().resolve("amendments/planted"), bundle = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--bundle")) bundle = Path.of(args[++i]);
            else if (!args[i].startsWith("--")) dir = Path.of(args[i]);
        }
        final Path b = bundle;
        BundleSource src = b == null ? () -> App.class.getResourceAsStream("/bundle/ct-graph.json.gz") : () -> Files.newInputStream(b);
        boolean ok = true;
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(x -> x.toString().endsWith(".json")).sorted().toList(); }
        for (Path f : files) {
            JsonNode planted = App.M.readTree(f.toFile());
            Map<String, Object> delta = App.M.convertValue(planted.get("delta"), new TypeReference<LinkedHashMap<String, Object>>() { });
            Path work = Files.createTempDirectory("whatif-check-");
            Map<String, Object> r = simulate(src, delta, LocalDate.parse(planted.get("asOf").asText()), work, false, x -> { });
            JsonNode got = App.M.readTree(App.M.writeValueAsString(summary(r)));
            List<String> bad = new ArrayList<>();
            for (String k : List.of("findings", "reconsent", "procedures"))
                if (!planted.path("expect").path(k).equals(got.path(k))) bad.add(k);
            ok &= bad.isEmpty();
            @SuppressWarnings("unchecked") Map<String, Map<String, List<String>>> fs = (Map<String, Map<String, List<String>>>) r.get("findings");
            System.out.printf("%-16s %s  new %d, avoided %d, re-consent %d, %s s%n", f.getFileName().toString().replace(".json", ""),
                    bad.isEmpty() ? "ok" : "FAIL " + bad, count(fs.get("forwardNew")), count(fs.get("avoided")), rows(r.get("reconsent")).size(),
                    ((Map<?, ?>) r.get("seconds")).get("total"));
            if (!bad.isEmpty()) System.out.println("    got " + got);
        }
        System.exit(ok ? 0 : 1);
    }
}
