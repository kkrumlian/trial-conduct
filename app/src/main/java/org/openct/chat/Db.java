package org.openct.chat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.temporal.Temporal;
import java.util.List;
import java.util.Map;

/**
 * The graph database, queried in openCypher. Two implementations, picked by GRAPH_MODE:
 * {@link EmbeddedDb} (ArcadeDB inside this JVM, the default) and {@link RemoteDb} (an ArcadeDB server over Bolt).
 * Both return the same plain Java values, so the tools and the Graph tab don't care which one they get.
 */
public interface Db extends AutoCloseable {

    /** Run a query and return rows of plain Java values (strings, numbers, booleans, lists, maps); never commits. */
    List<Map<String, Object>> read(String cypher, Map<String, Object> params);

    /** Run a query and collect every node and relationship in its results (paths included), keyed by record id. Never commits. */
    void readGraph(String cypher, Map<String, Object> params, Map<String, Map<String, Object>> nodes, Map<String, Map<String, Object>> rels);

    /** Run a write in its own transaction and commit it. */
    void write(String cypher, Map<String, Object> params);

    /** Run a write that returns one number (e.g. a batch delete) and commit it. */
    long writeCount(String cypher);

    /** Where the data lives, for the log. */
    String describe();

    @Override
    void close();

    default long count(String cypher) {
        Object v = read(cypher, Map.of()).get(0).values().iterator().next();
        return ((Number) v).longValue();
    }

    /** Same conversions as the earlier Python MCP server's _clean(): dates to ISO strings, floats to 2 decimals, whole numbers to long. */
    static Object cleanScalar(Object v) {
        if (v instanceof Temporal t) return t.toString();
        if (v instanceof Double d) return d.isNaN() || d.isInfinite() ? d : new BigDecimal(d).setScale(2, RoundingMode.HALF_EVEN).doubleValue();
        if (v instanceof Float f) return cleanScalar(f.doubleValue());
        if (v instanceof Integer i) return i.longValue();
        if (v instanceof Short s) return s.longValue();
        if (v instanceof Byte b) return b.longValue();
        if (v instanceof BigDecimal b) return cleanScalar(b.doubleValue());
        return v;
    }
}
