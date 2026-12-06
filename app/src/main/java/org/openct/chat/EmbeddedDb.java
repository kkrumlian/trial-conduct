package org.openct.chat;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.Document;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.opencypher.Labels;
import com.arcadedb.query.opencypher.temporal.CypherTemporalValue;
import com.arcadedb.query.opencypher.traversal.TraversalPath;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;

import java.nio.file.Path;
import java.util.*;

/**
 * Embedded ArcadeDB (Apache 2.0) running inside this JVM, queried in openCypher (GRAPH_MODE=embedded, the default).
 * Reads go through {@code query()}, which refuses any statement that changes data, and run in a transaction that is
 * always rolled back, so tools can never change data.
 */
final class EmbeddedDb implements Db {
    static final String LANG = "opencypher";
    private final DatabaseFactory factory;
    private final Database db;
    private final Path dir;

    EmbeddedDb(Path dir) {
        this.dir = dir;
        factory = new DatabaseFactory(dir.toString());
        db = factory.exists() ? factory.open() : factory.create();
    }

    @Override
    public List<Map<String, Object>> read(String cypher, Map<String, Object> params) {
        List<Map<String, Object>> rows = new ArrayList<>();
        db.begin();
        try (ResultSet rs = db.query(LANG, cypher, params)) {
            while (rs.hasNext()) {
                Result r = rs.next();
                Map<String, Object> out = new LinkedHashMap<>();
                for (String c : r.getPropertyNames()) out.put(c, clean(r.getProperty(c)));
                rows.add(out);
            }
        } finally {
            db.rollback();
        }
        return rows;
    }

    @Override
    public void readGraph(String cypher, Map<String, Object> params, Map<String, Map<String, Object>> nodes, Map<String, Map<String, Object>> rels) {
        db.begin();
        try (ResultSet rs = db.query(LANG, cypher, params)) {
            while (rs.hasNext()) {
                Result r = rs.next();
                for (String c : r.getPropertyNames()) collect(r.getProperty(c), nodes, rels);
            }
        } finally {
            db.rollback();
        }
    }

    private static String id(Document d) { return d.getIdentity().toString(); }

    private static List<String> labels(Vertex v) { return new ArrayList<>(Labels.getLabels(v)); }

    private static void collect(Object v, Map<String, Map<String, Object>> nodes, Map<String, Map<String, Object>> rels) {
        if (v instanceof Vertex n) {
            nodes.computeIfAbsent(id(n), id -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("labels", labels(n));
                Map<String, Object> props = new LinkedHashMap<>();
                for (String k : n.getPropertyNames()) props.put(k, clean(n.get(k)));
                m.put("props", props);
                return m;
            });
        } else if (v instanceof Edge r) {
            collect(r.getOutVertex(), nodes, rels);
            collect(r.getInVertex(), nodes, rels);
            rels.computeIfAbsent(id(r), id -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("source", r.getOut().toString());
                m.put("target", r.getIn().toString());
                m.put("type", r.getTypeName());
                return m;
            });
        } else if (v instanceof TraversalPath p) {
            p.getVertices().forEach(x -> collect(x, nodes, rels));
            p.getEdges().forEach(x -> collect(x, nodes, rels));
        } else if (v instanceof Result r && r.isElement()) {
            collect(r.getElement().get(), nodes, rels);
        } else if (v instanceof Iterable<?> it) {
            it.forEach(x -> collect(x, nodes, rels));
        } else if (v instanceof Map<?, ?> m) {
            m.values().forEach(x -> collect(x, nodes, rels));
        }
    }

    @Override
    public void write(String cypher, Map<String, Object> params) {
        db.transaction(() -> db.command(LANG, cypher, params).close());
    }

    @Override
    public long writeCount(String cypher) {
        long[] n = {0};
        db.transaction(() -> {
            try (ResultSet rs = db.command(LANG, cypher, Map.of())) {
                if (rs.hasNext()) {
                    Result r = rs.next();
                    Object v = r.getProperty(r.getPropertyNames().iterator().next());
                    n[0] = v == null ? 0 : ((Number) v).longValue();
                }
            }
        });
        return n[0];
    }

    @Override
    public String describe() { return "embedded ArcadeDB at " + dir; }

    /** Engine values to plain Java values; scalars go through {@link Db#cleanScalar}. */
    static Object clean(Object v) {
        if (v == null) return null;
        if (v instanceof CypherTemporalValue t) return t.toString();
        if (v instanceof Vertex n) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("_labels", labels(n));
            for (String k : n.getPropertyNames()) m.put(k, clean(n.get(k)));
            return m;
        }
        if (v instanceof Edge r) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("_type", r.getTypeName());
            for (String k : r.getPropertyNames()) m.put(k, clean(r.get(k)));
            return m;
        }
        if (v instanceof TraversalPath p) {
            List<Object> out = new ArrayList<>();
            p.getVertices().forEach(x -> out.add(clean(x)));
            return out;
        }
        if (v instanceof Result r) {
            if (r.isElement()) return clean(r.getElement().get());
            Map<String, Object> out = new LinkedHashMap<>();
            for (String k : r.getPropertyNames()) out.put(k, clean(r.getProperty(k)));
            return out;
        }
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
        if (v.getClass().isArray()) {
            List<Object> out = new ArrayList<>();
            int n = java.lang.reflect.Array.getLength(v);
            for (int i = 0; i < n; i++) out.add(clean(java.lang.reflect.Array.get(v, i)));
            return out;
        }
        return Db.cleanScalar(v);
    }

    @Override
    public void close() {
        if (db.isOpen()) db.close();
        factory.close();
    }
}
