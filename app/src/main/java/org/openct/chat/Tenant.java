package org.openct.chat;

import com.fasterxml.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A tenant: one customer's space. Every study, user, upload and setting belongs to exactly one tenant, and each tenant
 * has its own graph database, so nothing is shared between tenants.
 * <p>
 * Self-hosted installs run a single tenant called {@code default}; hosted installs list more in {@code TENANTS}.
 * Both go through the same code: every request is answered from the tenant of the person (or token) making it.
 * <p>
 * On disk a tenant keeps {@code DATA_DIR/tenants/<id>/}: {@code studies.json} (the studies it holds and the bundle each
 * came from, so the database can be rebuilt), {@code settings.json} and, later, its uploads. Its embedded database is
 * {@code DATA_DIR/tenants/<id>/graph}, except the default tenant's, which stays at {@code DATA_DIR/graph} where earlier
 * versions kept it. In remote mode the default tenant uses {@code ARCADEDB_DATABASE} and the others
 * {@code ARCADEDB_DATABASE_<id>}, created on the server when missing.
 */
final class Tenant {
    static final String DEFAULT_ID = "default";
    /** Marks a registry entry whose study came from the startup bundle (the one in the jar, or BUNDLE). */
    static final String STARTUP_BUNDLE = "startup";

    final String id, name;
    final Path dir;
    final Map<String, Object> status = Collections.synchronizedMap(new LinkedHashMap<>());
    volatile Db db;
    volatile Tools tools;
    volatile GraphView graph;
    /** Held while the database is being loaded or rebuilt, so two loads never run at once. */
    final ReentrantLock loadLock = new ReentrantLock();

    Tenant(String id, String name) {
        this.id = id;
        this.name = name;
        this.dir = App.DATA_DIR.resolve("tenants").resolve(id).toAbsolutePath().normalize();
        status.put("phase", "starting");
        status.put("detail", "");
        status.put("subjects", null);
    }

    boolean ready() { return "ready".equals(status.get("phase")) && db != null; }

    boolean isDefault() { return DEFAULT_ID.equals(id); }

    // ------------------------------------------------------------------ the tenant's database
    String databaseName() { return isDefault() ? App.ARCADEDB_DATABASE : App.ARCADEDB_DATABASE + "_" + id; }

    Path embeddedDir() {
        return isDefault() ? App.DATA_DIR.resolve("graph").toAbsolutePath().normalize() : dir.resolve("graph");
    }

    /** A remote database the app made for this tenant is the app's to wipe; the default one may be shared with other tools. */
    boolean mayWipe() { return App.GRAPH_MODE.equals("embedded") || !isDefault() || App.ARCADEDB_ALLOW_WIPE; }

    void open() throws IOException {
        Files.createDirectories(dir);
        status.put("phase", "starting");
        switch (App.GRAPH_MODE) {
            case "embedded" -> {
                status.put("detail", "starting embedded ArcadeDB");
                db = new EmbeddedDb(embeddedDir());
            }
            case "remote" -> {
                status.put("detail", "connecting to ArcadeDB at " + App.ARCADEDB_URI);
                if (!isDefault()) RemoteDb.ensureDatabase(App.ARCADEDB_URI, App.ARCADEDB_USER, App.ARCADEDB_PASSWORD, databaseName());
                db = new RemoteDb(App.ARCADEDB_URI, App.ARCADEDB_USER, App.ARCADEDB_PASSWORD, databaseName());
            }
            default -> throw new IllegalArgumentException("GRAPH_MODE must be embedded or remote, not '" + App.GRAPH_MODE + "'");
        }
        App.log("tenant " + id + ": graph " + db.describe());
    }

    /** Fills the database on first start, registers what it holds, and makes the tools. */
    void start() throws Exception {
        open();
        ensureData();
        tools = new Tools(db, App.today());
        graph = new GraphView(db, this::asOf, tools);
        status.put("phase", "ready");
        status.put("detail", "");
        App.log("tenant " + id + " ready: " + status.get("subjects") + " subjects, " + studies().size() + " studies");
        Findings.refreshQuietly(this, "startup");
    }

    // ------------------------------------------------------------------ dates
    /** A demo study: loaded from the startup bundle when that is the demo (synthetic data). */
    boolean isDemo(String studyId) {
        if (studyId == null || !startupIsDemo()) return false;
        for (var e : studies()) if (studyId.equals(e.get("studyId"))) return STARTUP_BUNDLE.equals(e.get("bundle"));
        return false;
    }

    /** The date a study's rules and tools are evaluated as of: a fixed date (CT_AS_OF) for demo studies, today for live ones. */
    LocalDate asOf(String studyId) { return isDemo(studyId) ? App.DEMO_AS_OF : App.today(); }

    /**
     * The tools as of the right date for one call: the study the arguments name (or the subject's study), else the
     * study the tools pick when none is named (the first with subject data).
     */
    Tools toolsFor(Map<String, Object> args) { return tools.at(asOf(studyFor(args))); }

    /** The study a tool call is about: as {@link #toolsFor}. Null only when the tenant has no study. */
    String studyFor(Map<String, Object> args) {
        String sid = null;
        Object study = args == null ? null : args.get("study"), subject = args == null ? null : args.get("subject");
        List<String> ids = studyIds();
        if (study != null && !String.valueOf(study).isBlank()) {
            String s = String.valueOf(study).trim();
            for (String x : ids) if (x.equalsIgnoreCase(s)) sid = x;
            if (sid == null) for (String x : ids) if (x.toLowerCase().contains(s.toLowerCase())) { sid = x; break; }
        }
        if (sid == null && subject != null && !String.valueOf(subject).isBlank()) {
            String s = String.valueOf(subject).trim();
            var r = db.read("MATCH (x:StudySubject) WHERE x.subjectKey = $s OR x.studyId + '|' + x.subjectKey = $s RETURN x.studyId AS id ORDER BY id LIMIT 1", Map.of("s", s));
            if (!r.isEmpty()) sid = String.valueOf(r.get(0).get("id"));
        }
        if (sid == null) {
            var r = db.read("MATCH (s:Study) RETURN s.studyId AS id ORDER BY EXISTS { MATCH (:StudySubject {studyId: s.studyId}) } DESC, s.studyId LIMIT 1", Map.of());
            if (!r.isEmpty()) sid = String.valueOf(r.get(0).get("id"));
        }
        return sid;
    }

    long subjectCount() { return db.count("MATCH (s:StudySubject) RETURN count(s) AS n"); }

    List<String> studyIds() {
        List<String> out = new ArrayList<>();
        for (var r : db.read("MATCH (s:Study) RETURN s.studyId AS id ORDER BY id", Map.of())) out.add(String.valueOf(r.get("id")));
        return out;
    }

    void ensureData() throws Exception {
        Map<String, Object> settings = settings();
        boolean initialized = Boolean.TRUE.equals(settings.get("initialized"));
        List<String> existing = studyIds();
        switch (App.LOAD_ON_START) {
            case "always" -> {
                // start again from the startup bundle, keeping the studies added in the app (their bundles are on disk)
                if (!mayWipe()) throw new IllegalArgumentException("LOAD_ON_START=always would wipe the remote database " + databaseName()
                        + " at " + App.ARCADEDB_URI + "; set ARCADEDB_ALLOW_WIPE=true as well if that is what you want");
                List<Map<String, Object>> keep = new ArrayList<>();
                for (var e : studies()) if (e.get("uploadId") != null) keep.add(e);
                saveStudies(keep);
                App.log("tenant " + id + ": LOAD_ON_START=always: reloading the startup bundle" + (keep.isEmpty() ? "" : " and " + keep.size() + " studies added in the app"));
                rebuild(true);
            }
            case "auto" -> {
                if (!initialized && existing.isEmpty()) {
                    App.log("tenant " + id + ": empty database, loading the startup bundle");
                    loadStartupBundle();
                } else if (!initialized) {
                    // a database filled by an earlier version or by the Python loaders: record what is there
                    App.log("tenant " + id + ": database already has " + existing.size() + " studies; skipping load (LOAD_ON_START=auto)");
                    registerExisting(existing);
                } else {
                    App.log("tenant " + id + ": database has " + existing.size() + " studies; skipping load (LOAD_ON_START=auto)");
                    registerExisting(existing);
                }
            }
            default -> {
                App.log("tenant " + id + ": LOAD_ON_START=never; not loading");
                registerExisting(existing);
            }
        }
        settings = settings();
        settings.put("initialized", true);
        saveSettings(settings);
        status.put("subjects", subjectCount());
    }

    /** Studies in the database but not in studies.json (loaded outside the app) are recorded with no bundle. */
    private void registerExisting(List<String> ids) throws IOException {
        List<Map<String, Object>> reg = studies();
        Set<String> known = new HashSet<>();
        for (var e : reg) known.add(String.valueOf(e.get("studyId")));
        boolean changed = false;
        Set<String> startup = startupStudyIds();
        for (String s : ids)
            if (!known.contains(s)) {
                // a study the startup bundle holds was almost certainly loaded from it (by an earlier version), so it can be reloaded
                reg.add(startup.contains(s) ? entry(s, "startup", STARTUP_BUNDLE, null) : entry(s, "existing", null, null));
                changed = true;
            }
        for (var e : reg)   // recorded earlier with no bundle, but the startup bundle holds it
            if (e.get("bundle") == null && startup.contains(String.valueOf(e.get("studyId")))) {
                e.put("origin", "startup");
                e.put("bundle", STARTUP_BUNDLE);
                changed = true;
            }
        // and forget entries whose study is no longer in the database
        changed |= reg.removeIf(e -> !ids.contains(String.valueOf(e.get("studyId"))));
        if (changed) saveStudies(reg);
    }

    static Map<String, Object> entry(String studyId, String origin, String bundle, String uploadId) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("studyId", studyId);
        e.put("origin", origin);          // startup | import | existing
        e.put("bundle", bundle);          // "startup", a path, or null when the app can't reload it
        e.put("uploadId", uploadId);
        e.put("addedAt", Instant.now().toString());
        return e;
    }

    private static volatile Set<String> startupIds;

    /** The study IDs in the startup bundle (read once). */
    static Set<String> startupStudyIds() {
        if (startupIds == null) {
            Set<String> ids = new LinkedHashSet<>();
            try (InputStream in = new java.util.zip.GZIPInputStream(Tenant.defaultTenant().startupBundle())) {
                var b = App.M.readTree(in);
                for (var step : b.path("steps"))
                    if (step.path("cypher").asText().contains("MERGE (n:Study {"))
                        for (var r : step.path("rows")) ids.add(r.path("id").path("studyId").asText());
            } catch (Exception e) {
                App.log("can't read the study IDs in the startup bundle: " + e.getMessage());
            }
            startupIds = ids;
        }
        return startupIds;
    }

    /** The startup bundle is the demo (synthetic data) unless BUNDLE points at another one; DEMO_BUNDLE overrides. */
    static boolean startupIsDemo() { return Boolean.parseBoolean(App.env("DEMO_BUNDLE", String.valueOf(App.BUNDLE.isBlank()))); }

    /** Hidden studies: still in the database, but left out of the study selector and the assistant's list of studies. */
    @SuppressWarnings("unchecked")
    Set<String> hiddenStudies() {
        Object h = settings().get("hiddenStudies");
        return h instanceof List<?> l ? new LinkedHashSet<>((List<String>) l) : new LinkedHashSet<>();
    }

    void setHidden(String studyId, boolean hidden) throws IOException {
        synchronized (files) {
            Map<String, Object> s = settings();
            Set<String> h = hiddenStudies();
            if (hidden) h.add(studyId); else h.remove(studyId);
            s.put("hiddenStudies", new ArrayList<>(h));
            saveSettings(s);
        }
    }

    /**
     * Takes a study out of the tenant: it and every study loaded from the same bundle (the demo bundle holds two) are
     * dropped from studies.json, and the database is rebuilt from the bundles of the studies that remain.
     * Returns the study IDs removed.
     */
    List<String> deleteStudy(String studyId) throws Exception {
        List<Map<String, Object>> reg = studies();
        Map<String, Object> e = reg.stream().filter(x -> studyId.equals(x.get("studyId"))).findFirst().orElse(null);
        if (e == null) throw new IllegalArgumentException("Study " + studyId + " is not in this tenant");
        if (e.get("bundle") == null) throw new IllegalStateException("Study " + studyId + " was loaded outside the app, so the app can't take it out on its own. "
                + "Restart once with LOAD_ON_START=always to reload the database from the studies it knows about.");
        Object bundle = e.get("bundle");
        List<String> removed = new ArrayList<>();
        for (var x : reg) if (bundle.equals(x.get("bundle"))) removed.add(String.valueOf(x.get("studyId")));
        List<Map<String, Object>> before = new ArrayList<>(reg);
        reg.removeIf(x -> bundle.equals(x.get("bundle")));
        saveStudies(reg);
        try {
            rebuild(false);
        } catch (Exception ex) {
            saveStudies(before);   // nothing was wiped if the rebuild refused to start; put the record back
            throw ex;
        }
        Findings.forget(this, removed);
        synchronized (files) {
            Map<String, Object> s = settings();
            Set<String> h = hiddenStudies();
            h.removeAll(removed);
            s.put("hiddenStudies", new ArrayList<>(h));
            saveSettings(s);
        }
        App.log("tenant " + id + ": deleted " + removed);
        return removed;
    }

    InputStream startupBundle() throws IOException {
        InputStream in = App.BUNDLE.isBlank() ? App.class.getResourceAsStream("/bundle/ct-graph.json.gz") : Files.newInputStream(Path.of(App.BUNDLE));
        if (in == null) throw new IllegalStateException("No data bundle in the jar and BUNDLE not set");
        return in;
    }

    private void loadStartupBundle() throws Exception {
        List<String> before = studyIds();
        status.put("phase", "loading");
        status.put("detail", "loading study data");
        App.log("tenant " + id + ": loading study data from " + (App.BUNDLE.isBlank() ? "the bundle in the jar" : App.BUNDLE));
        try (InputStream in = startupBundle()) {
            BundleLoader.load(db, in, App::log);
        }
        List<Map<String, Object>> reg = studies();
        for (String s : studyIds()) if (!before.contains(s)) reg.add(entry(s, "startup", STARTUP_BUNDLE, null));
        saveStudies(reg);
    }

    /** Loads one bundle on top of what is there (loads are MERGEs, so other studies are left alone). */
    void loadBundle(Path bundle) throws Exception {
        try (InputStream in = Files.newInputStream(bundle)) {
            BundleLoader.load(db, in, App::log);
        }
    }

    /**
     * Wipes the database and loads every study in studies.json again from its bundle. Used to take a study out
     * (deleting a study's records one by one would need to know which shared records are still in use) and to
     * replace a study's design. Studies loaded outside the app have no bundle, so a rebuild refuses while any are there.
     */
    void rebuild(boolean withStartup) throws Exception {
        loadLock.lock();
        try {
            if (!mayWipe()) throw new IllegalStateException("The database " + databaseName() + " may be shared, so the app won't wipe it; set ARCADEDB_ALLOW_WIPE=true to allow this");
            List<Map<String, Object>> reg = studies();
            for (var e : reg)
                if (e.get("bundle") == null)
                    throw new IllegalStateException("Study " + e.get("studyId") + " was loaded outside the app, so it can't be loaded again. "
                            + "Restart once with LOAD_ON_START=always to reload the startup bundle and the studies added in the app.");
            status.put("phase", "loading");
            status.put("detail", "deleting existing data");
            long deleted = 0, batch;
            // findings and their runs are the app's own records, not study data: they stay, and the next run re-links them
            while ((batch = db.writeCount("MATCH (n) WHERE " + Findings.NOT_APP_OWNED + " WITH n LIMIT 10000 DETACH DELETE n RETURN count(*) AS c")) > 0) deleted += batch;
            App.log("tenant " + id + ": deleted " + deleted + " nodes");
            Set<String> done = new LinkedHashSet<>();
            if (withStartup) {
                loadStartupBundleOnly(reg);
                done.add(STARTUP_BUNDLE);
            }
            for (var e : studies()) {
                String b = String.valueOf(e.get("bundle"));
                if (!done.add(b)) continue;
                status.put("detail", "loading " + e.get("studyId"));
                if (b.equals(STARTUP_BUNDLE)) {
                    try (InputStream in = startupBundle()) { BundleLoader.load(db, in, App::log); }
                } else {
                    loadBundle(Path.of(b));
                }
            }
            if (withStartup) pruneStartup();
            status.put("subjects", subjectCount());
            status.put("phase", "ready");
            status.put("detail", "");
            if (tools != null) Findings.refreshQuietly(this, "load");   // only studies still in the graph take part
        } catch (Exception e) {
            status.put("phase", db != null ? "ready" : "error");
            status.put("detail", "");
            throw e;
        } finally {
            loadLock.unlock();
        }
    }

    /** Loads the startup bundle and records the studies it holds (used by LOAD_ON_START=always). */
    private void loadStartupBundleOnly(List<Map<String, Object>> reg) throws Exception {
        status.put("detail", "loading study data");
        try (InputStream in = startupBundle()) { BundleLoader.load(db, in, App::log); }
        Set<String> known = new HashSet<>();
        for (var e : reg) known.add(String.valueOf(e.get("studyId")));
        List<Map<String, Object>> out = new ArrayList<>();
        for (String s : studyIds()) if (!known.contains(s)) out.add(entry(s, "startup", STARTUP_BUNDLE, null));
        out.addAll(reg);
        saveStudies(out);
    }

    /** After a rebuild, startup entries for studies the bundle no longer holds are dropped. */
    private void pruneStartup() throws IOException {
        List<String> ids = studyIds();
        List<Map<String, Object>> reg = studies();
        if (reg.removeIf(e -> STARTUP_BUNDLE.equals(e.get("bundle")) && !ids.contains(String.valueOf(e.get("studyId"))))) saveStudies(reg);
    }

    // ------------------------------------------------------------------ studies.json and settings.json
    private final Object files = new Object();

    List<Map<String, Object>> studies() { return readList(dir.resolve("studies.json")); }

    void saveStudies(List<Map<String, Object>> list) throws IOException { write(dir.resolve("studies.json"), list); }

    Map<String, Object> settings() {
        synchronized (files) {
            Path p = dir.resolve("settings.json");
            if (!Files.exists(p)) return new LinkedHashMap<>();
            try { return App.M.readValue(p.toFile(), new TypeReference<LinkedHashMap<String, Object>>() { }); }
            catch (IOException e) { throw new IllegalStateException("Can't read " + p + ": " + e.getMessage(), e); }
        }
    }

    void saveSettings(Map<String, Object> s) throws IOException { write(dir.resolve("settings.json"), s); }

    private List<Map<String, Object>> readList(Path p) {
        synchronized (files) {
            if (!Files.exists(p)) return new ArrayList<>();
            try { return App.M.readValue(p.toFile(), new TypeReference<ArrayList<Map<String, Object>>>() { }); }
            catch (IOException e) { throw new IllegalStateException("Can't read " + p + ": " + e.getMessage(), e); }
        }
    }

    private void write(Path p, Object value) throws IOException {
        synchronized (files) {
            Files.createDirectories(p.getParent());
            Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
            App.M.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), value);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    void close() { if (db != null) db.close(); }

    // ------------------------------------------------------------------ the tenants of this install
    static final Map<String, Tenant> ALL = loadTenants();

    /**
     * {@code default} always exists. TENANTS adds more for a hosted install, comma separated, each {@code id} or
     * {@code id:Display name}; ids are lower-case letters, digits and hyphens.
     */
    static Map<String, Tenant> loadTenants() {
        Map<String, Tenant> m = new LinkedHashMap<>();
        m.put(DEFAULT_ID, new Tenant(DEFAULT_ID, App.env("TENANT_NAME", "Default")));
        for (String part : App.env("TENANTS", "").split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int i = p.indexOf(':');
            String id = (i < 0 ? p : p.substring(0, i)).trim().toLowerCase(), name = i < 0 ? id : p.substring(i + 1).trim();
            if (!validId(id)) throw new IllegalArgumentException("TENANTS: '" + id + "' is not a valid tenant id (lower-case letters, digits and hyphens, 1 to 40)");
            if (!id.equals(DEFAULT_ID)) m.put(id, new Tenant(id, name));
        }
        return Collections.unmodifiableMap(m);
    }

    static boolean validId(String id) { return id.matches("[a-z0-9][a-z0-9-]{0,39}"); }

    static Tenant get(String id) { return ALL.get(id == null || id.isBlank() ? DEFAULT_ID : id); }

    static Tenant of(Access.Principal p) { return get(p.tenant()); }

    static Tenant defaultTenant() { return ALL.get(DEFAULT_ID); }
}
