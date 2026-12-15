package io.github.minecraftdb;

import java.util.*;

/** TableIndex and ValueCache without Bukkit. */
public final class IndexTest {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    public static void main(String[] args) {
        TableIndex idx = new TableIndex(27);
        check(idx.firstFree() == null && idx.slots() == 0, "no barrels, no free slot");
        idx.addBarrel(); idx.addBarrel();
        check(Arrays.equals(idx.firstFree(), new int[] {0, 0}) && idx.freeSlots() == 54, "first free slot");
        for (int i = 0; i < 27; i++) idx.put("k" + i, new TableIndex.Entry(0, i, 1, "e" + i, 2, 10));
        check(Arrays.equals(idx.firstFree(), new int[] {1, 0}), "free slot moves to next barrel");
        check(idx.records() == 27 && idx.pages() == 54 && idx.characters() == 270, "aggregates");
        idx.put("k3", new TableIndex.Entry(0, 3, 2, "x", 5, 100));
        check(idx.records() == 27 && idx.pages() == 57 && idx.characters() == 360 && idx.get("k3").version() == 2, "update in place adjusts aggregates");
        try { idx.put("other", new TableIndex.Entry(0, 5, 1, "y", 1, 1)); check(false, "slot collision must fail"); }
        catch (IllegalStateException expected) { check(true, "slot collision detected"); }
        check(idx.get("other") == null && idx.records() == 27, "failed put leaves index unchanged");
        idx.remove("k5");
        check(Arrays.equals(idx.firstFree(), new int[] {0, 5}) && idx.get("k5") == null && idx.records() == 26, "remove frees slot");
        check(idx.remove("missing") == null, "remove missing is a no-op");
        List<String> keys = idx.keys();
        List<String> sorted = new ArrayList<>(keys); Collections.sort(sorted);
        check(keys.equals(sorted), "keys are sorted");
        try { idx.put("bad", new TableIndex.Entry(9, 0, 1, "z", 1, 1)); check(false, "out of range"); }
        catch (IllegalArgumentException expected) { check(true, "slot range checked"); }
        // Large table: 64 barrels, 1728 records.
        TableIndex big = new TableIndex(27);
        for (int b = 0; b < 64; b++) big.addBarrel();
        for (int n = 0; n < 1728; n++) big.put(String.format("r%04d", n), new TableIndex.Entry(n / 27, n % 27, 1, "e", 100, 16000));
        check(big.firstFree() == null && big.freeSlots() == 0 && big.characters() == 1728L * 16000, "full table");
        long t0 = System.nanoTime();
        for (int n = 0; n < 100_000; n++) big.get(String.format("r%04d", n % 1728));
        check((System.nanoTime() - t0) / 1_000_000 < 2000, "lookups are cheap");

        ValueCache cache = new ValueCache(100);
        cache.put("t", "a", "x".repeat(40));
        cache.put("t", "b", "y".repeat(40));
        check(cache.size() == 80 && cache.entries() == 2, "cache size");
        cache.get("t", "a"); // a becomes most recently used
        cache.put("t", "c", "z".repeat(40));
        check(cache.get("t", "b") == null && cache.get("t", "a") != null && cache.get("t", "c") != null, "LRU evicts least recently used");
        cache.put("t", "huge", "h".repeat(101));
        check(cache.get("t", "huge") == null && cache.size() <= 100, "values above budget are not cached");
        cache.put("u", "a", "other table");
        cache.dropTable("t");
        check(cache.get("t", "a") == null && "other table".equals(cache.get("u", "a")), "dropTable is per table");
        cache.put("u", "a", "Grüße 📚");
        check("Grüße 📚".equals(cache.get("u", "a")) && cache.entries() == 1, "replace keeps one entry, exact value");
        cache.remove("u", "a");
        check(cache.size() == 0 && cache.entries() == 0, "remove updates size");
        System.out.println("Index: all " + checks + " checks passed (slots, aggregates, collisions, sorted keys, full table, LRU value cache).");
    }
}
