package org.openct.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * Loads a data bundle produced by loaders/export_bundle.py: schema and reference statements, then batched MERGEs.
 * These are the same statements the Python loader runs over Bolt, so the result is the graph synth/verify.py checks.
 */
public final class BundleLoader {
    private static final int BATCH = 2000;

    public static long[] load(Db db, InputStream in, Consumer<String> log) throws Exception {
        JsonNode b;
        try (InputStream gz = new GZIPInputStream(in)) {
            b = new ObjectMapper().readTree(gz);
        }
        if (!"open-ct-bundle/1".equals(b.path("format").asText())) throw new IllegalStateException("Not a Trial Conduct bundle");
        for (JsonNode st : b.get("setup")) db.write(st.asText(), Map.of()); // schema statements need their own transactions
        long nodes = 0, rels = 0;
        for (JsonNode step : b.get("steps")) {
            String cypher = step.get("cypher").asText();
            List<Object> rows = new ArrayList<>();
            for (JsonNode r : step.get("rows")) rows.add(decode(r));
            for (int i = 0; i < rows.size(); i += BATCH) {
                db.write(cypher, Map.of("rows", rows.subList(i, Math.min(rows.size(), i + BATCH))));
            }
            if ("nodes".equals(step.get("kind").asText())) nodes += rows.size(); else rels += rows.size();
        }
        log.accept("loaded bundle: " + nodes + " nodes, " + rels + " relationships");
        return new long[]{nodes, rels};
    }

    static Object decode(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isObject()) {
            if (n.size() == 1 && n.has("$date")) return LocalDate.parse(n.get("$date").asText());
            if (n.size() == 1 && n.has("$datetime")) return ZonedDateTime.parse(n.get("$datetime").asText());
            Map<String, Object> m = new LinkedHashMap<>();
            n.fields().forEachRemaining(e -> m.put(e.getKey(), decode(e.getValue())));
            return m;
        }
        if (n.isArray()) {
            List<Object> l = new ArrayList<>();
            n.forEach(x -> l.add(decode(x)));
            return l;
        }
        if (n.isBoolean()) return n.booleanValue();
        if (n.isIntegralNumber()) return n.longValue();
        if (n.isNumber()) return n.doubleValue();
        return n.asText();
    }
}
