package io.github.minecraftdb;

import java.util.*;
import java.util.function.Function;

/** Aggregation of per-table stats. One broken table never hides the others. Bukkit-free. */
public final class Stats {
    static final List<String> FIELDS = List.of("barrels", "records", "slots", "free_slots", "max_records", "pages", "characters");
    private Stats() {}

    public static Map<String, Object> aggregate(List<String> tables, Function<String, Map<String, Object>> one, String scannedAt, String note) {
        List<Map<String, Object>> all = new ArrayList<>();
        Map<String, Object> totals = new LinkedHashMap<>();
        for (String field : FIELDS) totals.put(field, 0L);
        int failed = 0;
        for (String table : tables) {
            Map<String, Object> stats;
            try {
                stats = one.apply(table);
                for (String field : FIELDS) totals.put(field, ((Number) totals.get(field)).longValue() + ((Number) stats.getOrDefault(field, 0)).longValue());
            } catch (RuntimeException e) {
                failed++;
                stats = new LinkedHashMap<>();
                stats.put("table", table);
                stats.put("error", Map.of("code", e instanceof RestApi.ApiException a ? a.code : "invalid_table", "message", String.valueOf(e.getMessage())));
            }
            all.add(stats);
        }
        totals.put("tables", all.size());
        totals.put("failed_tables", failed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tables", all); out.put("totals", totals); out.put("scanned_at", scannedAt); out.put("note", note);
        return out;
    }
}
