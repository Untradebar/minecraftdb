package io.github.minecraftdb;

import java.util.*;

/** LRU cache of decoded record values with a character budget across all tables. Server thread only. */
public final class ValueCache {
    private final long budget;
    private long size;
    private final LinkedHashMap<String, String> values = new LinkedHashMap<>(256, 0.75f, true);

    public ValueCache(long budgetChars) { this.budget = Math.max(0, budgetChars); }

    private static String k(String table, String key) { return table + '\u0000' + key; }

    public String get(String table, String key) { return values.get(k(table, key)); }

    public void put(String table, String key, String value) {
        remove(table, key);
        if (value.length() > budget) return;
        values.put(k(table, key), value);
        size += value.length();
        var it = values.entrySet().iterator();
        while (size > budget && it.hasNext()) { size -= it.next().getValue().length(); it.remove(); }
    }

    public void remove(String table, String key) {
        String old = values.remove(k(table, key));
        if (old != null) size -= old.length();
    }

    public void dropTable(String table) {
        String prefix = table + '\u0000';
        var it = values.entrySet().iterator();
        while (it.hasNext()) { var e = it.next(); if (e.getKey().startsWith(prefix)) { size -= e.getValue().length(); it.remove(); } }
    }

    public void clear() { values.clear(); size = 0; }
    public long size() { return size; }
    public int entries() { return values.size(); }
}
