package org.openct.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * "New study": an admin makes a study in their tenant from a USDM file, an OpenStudyBuilder study id, an ODM file, or
 * by typing it in. The importers stay in Python (core/loaders): the app runs app/importer/import_study.py as a
 * subprocess, which writes a bundle and a report; the admin reads the report, fills any design gaps (the day-0 visit,
 * windows, arms, epochs), and loads the bundle into the tenant's database next to its other studies.
 * <p>
 * Each import keeps everything in {@code DATA_DIR/tenants/<id>/imports/<import>/}: the files as received (for audit and
 * the ODM files tab), what was typed in, the gaps filled in, every bundle built and its report. The tenant's
 * studies.json points at the bundle that was loaded, so the database can be rebuilt from it.
 * <pre>
 * POST   /api/imports                 {source: file|osb|manual, osbId?, manual?}  -> the new import
 * PUT    /api/imports/{id}/files?name= raw file bytes (repeat for more files)
 * POST   /api/imports/{id}/run        {patch?}  -> runs the importer; returns the report
 * POST   /api/imports/{id}/load       loads the last bundle (replacing the study if this import loaded it before)
 * GET    /api/imports/{id}            the import and its last report
 * GET    /api/imports                 the tenant's imports, newest first
 * DELETE /api/imports/{id}            forgets an import that was never loaded
 * </pre>
 */
final class Imports {
    private Imports() { }

    static final String PYTHON = App.env("CT_PYTHON", "python3");
    static final long MAX_BYTES = Long.parseLong(App.env("IMPORT_MAX_MB", "200")) * 1024 * 1024;
    static final int TIMEOUT_SECONDS = Integer.parseInt(App.env("IMPORT_TIMEOUT_SECONDS", "600"));
    static final SecureRandom RNG = new SecureRandom();

    /** The core (importers) and the importer script: CT_CORE_DIR / CT_IMPORTER, else found next to the app. */
    static Path coreDir() {
        String c = App.env("CT_CORE_DIR", "");
        if (!c.isBlank()) return Path.of(c).toAbsolutePath().normalize();
        for (String p : List.of("../core", "core", "/opt/trial-conduct-chat/core"))
            if (Files.isDirectory(Path.of(p, "loaders"))) return Path.of(p).toAbsolutePath().normalize();
        return Path.of("../core").toAbsolutePath().normalize();
    }

    static Path importer() {
        String c = App.env("CT_IMPORTER", "");
        if (!c.isBlank()) return Path.of(c).toAbsolutePath().normalize();
        for (String p : List.of("importer/import_study.py", "app/importer/import_study.py", "/opt/trial-conduct-chat/importer/import_study.py"))
            if (Files.isRegularFile(Path.of(p))) return Path.of(p).toAbsolutePath().normalize();
        return Path.of("importer/import_study.py").toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ HTTP
    static void handle(HttpExchange ex) throws IOException {
        Access.Principal p = App.principal(ex);
        if (p == null) return;
        Tenant t = Tenant.of(p);
        String method = ex.getRequestMethod();
        String[] parts = ex.getRequestURI().getPath().replaceAll("/+$", "").split("/");   // "", api, imports, {id}, {action}
        String id = parts.length > 3 ? parts[3] : null, action = parts.length > 4 ? parts[4] : null;
        try {
            if (id == null && method.equals("GET")) { App.json(ex, 200, Map.of("imports", list(t))); return; }
            if (!p.admin()) { App.json(ex, 403, Map.of("error", "Only an admin can add studies.")); return; }
            if (id == null && method.equals("POST")) { App.json(ex, 200, create(t, p, App.M.readTree(ex.getRequestBody()))); return; }
            if (id == null || !id.matches("[a-z0-9]{10,40}")) { App.json(ex, 404, Map.of("error", "No such import")); return; }
            Path dir = t.dir.resolve("imports").resolve(id);
            if (!Files.isDirectory(dir)) { App.json(ex, 404, Map.of("error", "No such import")); return; }
            switch (method + " " + (action == null ? "" : action)) {
                case "GET " -> App.json(ex, 200, view(dir));
                case "PUT files" -> App.json(ex, 200, addFile(dir, App.param(ex, "name"), ex.getRequestBody()));
                case "POST run" -> {
                    byte[] body = ex.getRequestBody().readAllBytes();
                    JsonNode b = body.length == 0 ? App.M.createObjectNode() : App.M.readTree(body);
                    App.json(ex, 200, run(t, dir, b.path("patch")));
                }
                case "POST load" -> App.json(ex, 200, load(t, p, dir));
                case "DELETE " -> {
                    Map<String, Object> meta = meta(dir);
                    if (meta.get("loadedBundle") != null) { App.json(ex, 409, Map.of("error", "This import's study is loaded; delete the study instead.")); return; }
                    deleteTree(dir);
                    App.json(ex, 200, Map.of("ok", true));
                }
                default -> App.json(ex, 405, Map.of("error", "Not allowed: " + method + " " + ex.getRequestURI().getPath()));
            }
        } catch (UserError e) {
            App.json(ex, e.status, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            App.log("import error (tenant " + t.id + "): " + e);
            App.json(ex, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    /** A problem the admin can fix: shown to them as it is. */
    static final class UserError extends RuntimeException {
        final int status;
        UserError(int status, String message) { super(message); this.status = status; }
    }

    // ------------------------------------------------------------------ steps
    static Map<String, Object> create(Tenant t, Access.Principal p, JsonNode b) throws IOException {
        String source = b.path("source").asText("");
        if (!List.of("file", "osb", "manual").contains(source)) throw new UserError(400, "source must be file, osb or manual");
        byte[] raw = new byte[10];
        RNG.nextBytes(raw);
        String id = Long.toString(System.currentTimeMillis(), 36) + HexFormat.of().formatHex(raw).substring(0, 10);
        Path dir = t.dir.resolve("imports").resolve(id);
        Files.createDirectories(dir.resolve("files"));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("id", id);
        meta.put("source", source);
        meta.put("createdAt", Instant.now().toString());
        meta.put("createdBy", p.user());
        if (source.equals("osb")) {
            String osb = b.path("osbId").asText("").trim();
            if (!osb.matches("[A-Za-z0-9_.-]{1,80}")) throw new UserError(400, "Enter an OpenStudyBuilder study id, such as Study_000017.");
            meta.put("osbId", osb);
        }
        if (source.equals("manual")) {
            if (!b.path("manual").isObject()) throw new UserError(400, "Nothing was typed in.");
            App.M.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("manual.json").toFile(), b.get("manual"));
        }
        saveMeta(dir, meta);
        App.log("import " + id + " (tenant " + t.id + ", " + source + ") started by " + p.user());
        return view(dir);
    }

    static Map<String, Object> addFile(Path dir, String name, InputStream body) throws IOException {
        Map<String, Object> meta = meta(dir);
        if (!"file".equals(meta.get("source"))) throw new UserError(400, "This import doesn't take files.");
        if (meta.get("loadedBundle") != null) throw new UserError(409, "This import is already loaded; start a new study to add another.");
        if (name == null) throw new UserError(400, "name is required");
        String clean = Path.of(name).getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        if (clean.isBlank() || clean.startsWith(".")) throw new UserError(400, "Bad file name: " + name);
        Path out = dir.resolve("files").resolve(clean), tmp = out.resolveSibling(clean + ".part");
        long n = 0;
        try (InputStream in = body; OutputStream o = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) {
                n += r;
                if (n > MAX_BYTES) throw new UserError(413, clean + " is larger than " + (MAX_BYTES >> 20) + " MB (IMPORT_MAX_MB).");
                o.write(buf, 0, r);
            }
        } catch (UserError e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        if (n == 0) { Files.deleteIfExists(tmp); throw new UserError(400, clean + " is empty."); }
        Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        return view(dir);
    }

    /** Runs the importer on what this import holds, with the gaps filled in so far (patch), and keeps the report. */
    static synchronized Map<String, Object> run(Tenant t, Path dir, JsonNode patch) throws Exception {
        Map<String, Object> meta = meta(dir);
        int n = ((Number) meta.getOrDefault("runs", 0)).intValue() + 1;
        Path bundle = dir.resolve("bundle-" + n + ".json.gz"), report = dir.resolve("report-" + n + ".json"), log = dir.resolve("run-" + n + ".log");
        List<String> cmd = new ArrayList<>(List.of(PYTHON, importer().toString(), "--core", coreDir().toString(),
                "--out", bundle.toString(), "--report", report.toString()));
        switch (String.valueOf(meta.get("source"))) {
            case "file" -> {
                List<Path> files = files(dir);
                if (files.isEmpty()) throw new UserError(400, "Add a file first.");
                for (Path f : files) cmd.addAll(List.of("--in", "auto=" + f));
            }
            case "osb" -> cmd.addAll(List.of("--in", "osb=" + meta.get("osbId")));
            case "manual" -> cmd.addAll(List.of("--manual", dir.resolve("manual.json").toString(), "--usdm-out", dir.resolve("design.usdm.json").toString()));
            default -> throw new UserError(400, "Unknown source");
        }
        if (patch != null && patch.isObject() && patch.size() > 0) {
            App.M.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("patch.json").toFile(), patch);
        }
        if (Files.exists(dir.resolve("patch.json"))) cmd.addAll(List.of("--patch", dir.resolve("patch.json").toString()));
        App.log("import " + dir.getFileName() + ": running " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile());
        pb.environment().put("PYTHONHASHSEED", "0");
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new UserError(500, "Can't start the importer (" + PYTHON + "): " + e.getMessage() + ". Set CT_PYTHON to a Python 3 with rdflib and pyyaml.");
        }
        if (!proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new UserError(504, "The importer took longer than " + TIMEOUT_SECONDS + " s and was stopped.");
        }
        Map<String, Object> r;
        if (Files.exists(report)) {
            r = App.M.readValue(report.toFile(), new TypeReference<LinkedHashMap<String, Object>>() { });
        } else {
            r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "The importer stopped without a report: " + tail(log));
        }
        meta.put("runs", n);
        meta.put("lastRun", Instant.now().toString());
        if (Boolean.TRUE.equals(r.get("ok"))) {
            meta.put("bundle", bundle.toString());
            meta.put("report", report.getFileName().toString());
        } else {
            meta.put("failedReport", report.getFileName().toString());
        }
        meta.put("lastOk", r.get("ok"));
        saveMeta(dir, meta);
        App.log("import " + dir.getFileName() + ": " + (Boolean.TRUE.equals(r.get("ok")) ? "ok" : "failed: " + r.get("error")));
        return withConflicts(t, dir, view(dir), r);
    }

    /** Loads the last good bundle into the tenant's database and records the study. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> load(Tenant t, Access.Principal p, Path dir) throws Exception {
        Map<String, Object> meta = meta(dir);
        if (meta.get("bundle") == null || !Boolean.TRUE.equals(meta.get("lastOk"))) throw new UserError(400, "Check the import first; its last run didn't succeed.");
        Map<String, Object> rep = report(dir);
        List<String> ids = new ArrayList<>();
        for (Object s : (List<Object>) rep.getOrDefault("studies", List.of())) ids.add(String.valueOf(((Map<String, Object>) s).get("studyId")));
        String bundle = String.valueOf(meta.get("bundle"));
        String importId = String.valueOf(meta.get("id"));
        boolean replacing = false;
        if (!t.loadLock.tryLock(30, TimeUnit.SECONDS)) throw new UserError(409, "Another load is running in this tenant; try again shortly.");
        try {
            if (!t.ready()) throw new UserError(503, "The tenant isn't ready: " + t.status.get("phase"));
            List<Map<String, Object>> reg = t.studies();
            for (var e : reg) {
                String sid = String.valueOf(e.get("studyId"));
                if (!ids.contains(sid)) continue;
                if (importId.equals(e.get("uploadId"))) replacing = true;
                else throw new UserError(409, "Study " + sid + " is already in this tenant" + (e.get("demo") != null && Boolean.TRUE.equals(e.get("demo")) ? " (the demo study)" : "")
                        + ". Delete it first, or give the new one another study ID.");
            }
            List<String> inDb = t.studyIds();
            if (!replacing) for (String sid : ids) if (inDb.contains(sid)) throw new UserError(409, "Study " + sid + " is already in the database.");
            if (replacing) {
                for (var e : reg) if (importId.equals(e.get("uploadId"))) e.put("bundle", bundle);
                t.saveStudies(reg);
            } else {
                t.status.put("phase", "loading");
                t.status.put("detail", "loading " + String.join(", ", ids));
                try {
                    t.loadBundle(Path.of(bundle));
                } finally {
                    t.status.put("phase", "ready");
                    t.status.put("detail", "");
                }
                for (String sid : ids) {
                    Map<String, Object> e = Tenant.entry(sid, "import", bundle, importId);
                    e.put("addedBy", p.user());
                    e.put("source", String.valueOf(meta.get("source")));
                    reg.add(e);
                }
                t.saveStudies(reg);
            }
        } finally {
            t.loadLock.unlock();
        }
        if (!replacing) Findings.refreshQuietly(t, "load");   // a rebuild runs them itself
        if (replacing) t.rebuild(false);   // a study's design changed: load everything again so nothing of the old one is left
        t.status.put("subjects", t.subjectCount());
        meta.put("loadedBundle", bundle);
        meta.put("loadedAt", Instant.now().toString());
        meta.put("studyIds", ids);
        saveMeta(dir, meta);
        App.log("import " + importId + ": loaded " + ids + " into tenant " + t.id + (replacing ? " (replaced)" : "") + " by " + p.user());
        Map<String, Object> v = view(dir);
        v.put("loaded", ids);
        v.put("studies", App.studyList(t));
        return v;
    }

    /** Studies in the report that the tenant already holds from somewhere else. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withConflicts(Tenant t, Path dir, Map<String, Object> v, Map<String, Object> report) {
        v.put("report", report);
        List<String> conflicts = new ArrayList<>();
        if (t.ready()) {
            String importId = dir.getFileName().toString();
            Map<String, Object> mine = new HashMap<>();
            for (var e : t.studies()) mine.put(String.valueOf(e.get("studyId")), e.get("uploadId"));
            for (Object s : (List<Object>) report.getOrDefault("studies", List.of())) {
                String sid = String.valueOf(((Map<String, Object>) s).get("studyId"));
                if (mine.containsKey(sid) && !importId.equals(mine.get(sid))) conflicts.add(sid);
            }
        }
        v.put("conflicts", conflicts);
        return v;
    }

    // ------------------------------------------------------------------ files
    static List<Map<String, Object>> list(Tenant t) throws IOException {
        Path root = t.dir.resolve("imports");
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (var s = Files.list(root)) {
            for (Path d : s.filter(Files::isDirectory).toList()) {
                try { out.add(view(d)); } catch (Exception ignored) { }
            }
        }
        out.sort((a, b) -> String.valueOf(b.get("createdAt")).compareTo(String.valueOf(a.get("createdAt"))));
        return out;
    }

    static Map<String, Object> view(Path dir) throws IOException {
        Map<String, Object> v = new LinkedHashMap<>(meta(dir));
        v.remove("bundle");
        v.remove("loadedBundle");
        v.put("loaded", meta(dir).get("loadedBundle") != null);
        List<String> names = new ArrayList<>();
        for (Path f : files(dir)) names.add(f.getFileName().toString());
        v.put("files", names);
        if (Files.exists(dir.resolve("manual.json"))) v.put("manual", App.M.readTree(dir.resolve("manual.json").toFile()));
        if (Files.exists(dir.resolve("patch.json"))) v.put("patch", App.M.readTree(dir.resolve("patch.json").toFile()));
        Map<String, Object> r = report(dir);
        if (r != null) v.put("report", r);
        return v;
    }

    /** The report of the last run (good or not), or null before the first run. */
    static Map<String, Object> report(Path dir) throws IOException {
        Map<String, Object> meta = meta(dir);
        String name = Boolean.TRUE.equals(meta.get("lastOk")) ? (String) meta.get("report") : (String) meta.get("failedReport");
        if (name == null) return null;
        return App.M.readValue(dir.resolve(name).toFile(), new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    static List<Path> files(Path dir) throws IOException {
        Path f = dir.resolve("files");
        if (!Files.isDirectory(f)) return List.of();
        try (var s = Files.list(f)) {
            return s.filter(x -> Files.isRegularFile(x) && !x.getFileName().toString().endsWith(".part")).sorted().toList();
        }
    }

    static Map<String, Object> meta(Path dir) throws IOException {
        return App.M.readValue(dir.resolve("meta.json").toFile(), new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    static void saveMeta(Path dir, Map<String, Object> meta) throws IOException {
        Path tmp = dir.resolve("meta.json.tmp");
        App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), meta);
        Files.move(tmp, dir.resolve("meta.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static String tail(Path log) {
        try {
            String s = Files.readString(log, StandardCharsets.UTF_8).strip();
            return s.length() > 1500 ? "..." + s.substring(s.length() - 1500) : s;
        } catch (IOException e) {
            return "(no output)";
        }
    }

    static void deleteTree(Path dir) throws IOException {
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    // ------------------------------------------------------------------ the ODM files tab
    /** ODM files of this tenant's loaded imports, as manifest entries named imports/{import}/{file}. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> sourceFiles(Tenant t) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> loaded = new HashSet<>();
        for (var e : t.studies()) if (e.get("uploadId") != null) loaded.add(String.valueOf(e.get("uploadId")));
        for (String id : loaded) {
            Path dir = t.dir.resolve("imports").resolve(id);
            try {
                Map<String, Object> r = report(dir);
                if (r == null) continue;
                for (Object f : (List<Object>) r.getOrDefault("sourceFiles", List.of())) {
                    Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) f);
                    m.put("name", "imports/" + id + "/" + m.get("name"));
                    out.add(m);
                }
            } catch (IOException ignored) { }
        }
        return out;
    }

    /** The file behind an imports/{import}/{file} manifest name, or null. */
    static Path sourceFile(Tenant t, String name) {
        String[] p = name.split("/");
        if (p.length != 3 || !p[0].equals("imports") || !p[1].matches("[a-z0-9]{10,40}") || !p[2].matches("[A-Za-z0-9._-]+")) return null;
        Path f = t.dir.resolve("imports").resolve(p[1]).resolve("files").resolve(p[2]).normalize();
        return f.startsWith(t.dir) && Files.isRegularFile(f) ? f : null;
    }
}
