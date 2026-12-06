package org.openct.chat;

import org.neo4j.driver.AccessMode;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Logging;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.Value;
import org.neo4j.driver.types.Entity;
import org.neo4j.driver.types.IsoDuration;
import org.neo4j.driver.types.Node;
import org.neo4j.driver.types.Path;
import org.neo4j.driver.types.Relationship;

import java.util.*;

/**
 * An ArcadeDB server reached over Bolt (GRAPH_MODE=remote), the way the Python tools in the core submodule reach it
 * (core/graphdb.py), with the same ARCADEDB_* settings. The Bolt driver (Apache 2.0) is only the client; no Neo4j
 * server is involved. Reads run in read sessions, in a transaction that is always rolled back.
 */
final class RemoteDb implements Db {
    private final Driver driver;
    private final String uri, database;
    private final SessionConfig readSession, writeSession;

    RemoteDb(String uri, String user, String password, String database) {
        this.uri = uri;
        this.database = database;
        driver = GraphDatabase.driver(uri, AuthTokens.basic(user, password), Config.builder().withLogging(Logging.none()).build());
        try {
            driver.verifyConnectivity();
        } catch (RuntimeException e) {
            driver.close();
            throw new IllegalStateException("Can't reach the ArcadeDB server at " + uri + ": " + e.getMessage(), e);
        }
        readSession = SessionConfig.builder().withDatabase(database).withDefaultAccessMode(AccessMode.READ).build();
        writeSession = SessionConfig.builder().withDatabase(database).withDefaultAccessMode(AccessMode.WRITE).build();
    }

    @Override
    public List<Map<String, Object>> read(String cypher, Map<String, Object> params) {
        List<Map<String, Object>> rows = new ArrayList<>();
        readEach(cypher, params, rec -> {
            Map<String, Object> out = new LinkedHashMap<>();
            for (String c : rec.keys()) out.put(c, clean(rec.get(c)));
            rows.add(out);
        });
        return rows;
    }

    @Override
    public void readGraph(String cypher, Map<String, Object> params, Map<String, Map<String, Object>> nodes, Map<String, Map<String, Object>> rels) {
        readEach(cypher, params, rec -> rec.values().forEach(v -> collect(v.asObject(), nodes, rels)));
    }

    private void readEach(String cypher, Map<String, Object> params, java.util.function.Consumer<Record> each) {
        try (Session s = driver.session(readSession); Transaction tx = s.beginTransaction()) {
            try {
                Result rs = tx.run(cypher, params);
                while (rs.hasNext()) each.accept(rs.next());
            } finally {
                tx.rollback();
            }
        }
    }

    @Override
    public void write(String cypher, Map<String, Object> params) {
        try (Session s = driver.session(writeSession); Transaction tx = s.beginTransaction()) {
            tx.run(cypher, params).consume();
            tx.commit();
        }
    }

    @Override
    public long writeCount(String cypher) {
        try (Session s = driver.session(writeSession); Transaction tx = s.beginTransaction()) {
            Result rs = tx.run(cypher);
            long n = 0;
            if (rs.hasNext()) {
                Value v = rs.next().get(0);
                n = v.isNull() ? 0 : v.asLong();
            }
            rs.consume();
            tx.commit();
            return n;
        }
    }

    @Override
    public String describe() { return "ArcadeDB server at " + uri + ", database " + database; }

    /**
     * Creates the database on the server if it doesn't exist yet (a new tenant's). Bolt can't create databases, so this
     * uses ArcadeDB's HTTP API: ARCADEDB_HTTP_URL, by default port 2480 on the Bolt host.
     */
    static void ensureDatabase(String boltUri, String user, String password, String database) {
        java.net.URI b = java.net.URI.create(boltUri);
        String http = App.env("ARCADEDB_HTTP_URL", "http://" + b.getHost() + ":2480").replaceAll("/+$", "");
        String auth = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try {
            var exists = java.net.http.HttpRequest.newBuilder(java.net.URI.create(http + "/api/v1/exists/" + database))
                    .header("Authorization", auth).GET().build();
            var r = App.http.send(exists, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200 && App.M.readTree(r.body()).path("result").asBoolean(false)) return;
            var create = java.net.http.HttpRequest.newBuilder(java.net.URI.create(http + "/api/v1/server"))
                    .header("Authorization", auth).header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(App.M.writeValueAsString(Map.of("command", "create database " + database)))).build();
            r = App.http.send(create, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + r.statusCode() + ": " + r.body());
            App.log("created database " + database + " on the ArcadeDB server at " + http);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating database " + database, e);
        } catch (Exception e) {
            throw new IllegalStateException("Can't create database " + database + " through " + http + " (set ARCADEDB_HTTP_URL if the HTTP API is elsewhere): " + e.getMessage(), e);
        }
    }

    private static List<String> labels(Node n) {
        List<String> out = new ArrayList<>();
        n.labels().forEach(out::add);
        return out;
    }

    private static Map<String, Object> props(Entity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : e.keys()) m.put(k, clean(e.get(k).asObject()));
        return m;
    }

    private static void collect(Object v, Map<String, Map<String, Object>> nodes, Map<String, Map<String, Object>> rels) {
        if (v instanceof Node n) {
            nodes.computeIfAbsent(n.elementId(), id -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("labels", labels(n));
                m.put("props", props(n));
                return m;
            });
        } else if (v instanceof Relationship r) {
            // a bare relationship carries only its end ids; its nodes are collected when the query returns them
            rels.computeIfAbsent(r.elementId(), id -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("source", r.startNodeElementId());
                m.put("target", r.endNodeElementId());
                m.put("type", r.type());
                return m;
            });
        } else if (v instanceof Path p) {
            p.nodes().forEach(x -> collect(x, nodes, rels));
            p.relationships().forEach(x -> collect(x, nodes, rels));
        } else if (v instanceof Iterable<?> it) {
            it.forEach(x -> collect(x, nodes, rels));
        } else if (v instanceof Map<?, ?> m) {
            m.values().forEach(x -> collect(x, nodes, rels));
        }
    }

    /** Driver values to the same plain Java values {@link EmbeddedDb} returns. */
    static Object clean(Object v) {
        if (v instanceof Value val) return val.isNull() ? null : clean(val.asObject());
        if (v == null) return null;
        if (v instanceof Node n) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("_labels", labels(n));
            m.putAll(props(n));
            return m;
        }
        if (v instanceof Relationship r) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("_type", r.type());
            m.putAll(props(r));
            return m;
        }
        if (v instanceof Path p) {
            List<Object> out = new ArrayList<>();
            p.nodes().forEach(x -> out.add(clean(x)));
            return out;
        }
        if (v instanceof IsoDuration d) return d.toString();
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), clean(x)));
            return out;
        }
        if (v instanceof Iterable<?> it) {
            List<Object> out = new ArrayList<>();
            it.forEach(x -> out.add(clean(x)));
            return out;
        }
        return Db.cleanScalar(v);
    }

    @Override
    public void close() { driver.close(); }
}
