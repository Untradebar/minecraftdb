package io.github.minecraftdb;

import java.util.*;

/** Stats aggregation must survive one broken table and still sum the healthy ones. */
public final class StatsTest {
    private static int checks;
    private static void check(boolean ok, String name) { if (!ok) throw new AssertionError(name); checks++; }

    public static void main(String[] args) {
        Map<String, Object> out = Stats.aggregate(List.of("a", "broken", "b"), t -> {
            if (t.equals("broken")) throw new RestApi.ApiException(409, "barrel_missing", "A table barrel is missing.");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("table", t); m.put("barrels", 1); m.put("records", t.equals("a") ? 3 : 4); m.put("slots", 27L);
            m.put("free_slots", 20L); m.put("max_records", 1728L); m.put("pages", 10L); m.put("characters", 100L);
            return m;
        }, "now", "note");
        @SuppressWarnings("unchecked") List<Map<String, Object>> tables = (List<Map<String, Object>>) out.get("tables");
        @SuppressWarnings("unchecked") Map<String, Object> totals = (Map<String, Object>) out.get("totals");
        check(tables.size() == 3, "all tables listed");
        check(((Number) totals.get("records")).longValue() == 7, "healthy tables summed");
        check(((Number) totals.get("failed_tables")).intValue() == 1, "failure counted");
        @SuppressWarnings("unchecked") Map<String, Object> error = (Map<String, Object>) tables.get(1).get("error");
        check(error != null && error.get("code").equals("barrel_missing"), "error code kept");
        check(tables.get(1).get("table").equals("broken"), "broken table named");
        Map<String, Object> generic = Stats.aggregate(List.of("x"), t -> { throw new IllegalStateException("boom"); }, "now", "note");
        @SuppressWarnings("unchecked") Map<String, Object> e2 = (Map<String, Object>) ((List<Map<String, Object>>) generic.get("tables")).get(0).get("error");
        check(e2.get("code").equals("invalid_table") && e2.get("message").equals("boom"), "generic failure mapped");
        check(((Number) ((Map<?, ?>) Stats.aggregate(List.of(), t -> Map.of(), "now", "n").get("totals")).get("tables")).intValue() == 0, "empty");
        // Pretty pages are skipped for large values, kept for small ones; the data pages are unaffected.
        String small = "{\"a\":1}";
        StringBuilder big = new StringBuilder("{\"k\":\"");
        while (big.length() < BookLayout.PRETTY_MAX_CHARS + 10) big.append('x');
        big.append("\"}");
        check(!BookLayout.prettyPages(small).isEmpty(), "small JSON pretty printed");
        check(BookLayout.prettyPages(big.toString()).isEmpty(), "large JSON not pretty printed");
        BookLayout.Layout layout = BookLayout.build("t", "k", 1, big.toString());
        check(BookLayout.extract(layout.pages(), layout.dataStart(), layout.dataCount()).equals(big.toString()), "large value round trip");
        check(layout.pages().size() == 1 + layout.dataCount(), "large value has cover + data only");
        System.out.println("Stats: all " + checks + " checks passed (per-table failure isolation, totals, pretty-page limit).");
    }
}
