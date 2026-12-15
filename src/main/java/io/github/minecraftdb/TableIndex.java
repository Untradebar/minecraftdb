package io.github.minecraftdb;

import java.util.*;

/**
 * In-memory index of one table: key to slot plus per-record metadata and free-slot tracking.
 * Bukkit-free. Owned and mutated only on the server thread.
 */
public final class TableIndex {
    public record Entry(int barrel, int slot, long version, String etag, int pages, int chars) {}

    private final int slotsPerBarrel;
    private final TreeMap<String, Entry> entries = new TreeMap<>();
    private final List<BitSet> used = new ArrayList<>();
    private long pages, chars;

    public TableIndex(int slotsPerBarrel) { this.slotsPerBarrel = slotsPerBarrel; }

    public void addBarrel() { used.add(new BitSet(slotsPerBarrel)); }
    public int barrels() { return used.size(); }
    public int slots() { return used.size() * slotsPerBarrel; }
    public int records() { return entries.size(); }
    public int freeSlots() { return slots() - entries.size(); }
    public long pages() { return pages; }
    public long characters() { return chars; }
    public Entry get(String key) { return entries.get(key); }
    public List<String> keys() { return new ArrayList<>(entries.keySet()); }

    /** Adds or replaces a record. A different key already in the target slot is a corrupt index. */
    public void put(String key, Entry entry) {
        if (entry.barrel() < 0 || entry.barrel() >= used.size() || entry.slot() < 0 || entry.slot() >= slotsPerBarrel)
            throw new IllegalArgumentException("Slot outside the table.");
        Entry old = entries.get(key);
        boolean sameSlot = old != null && old.barrel() == entry.barrel() && old.slot() == entry.slot();
        if (!sameSlot && used.get(entry.barrel()).get(entry.slot())) throw new IllegalStateException("Slot already used by another key.");
        if (old != null) release(old);
        entries.put(key, entry);
        used.get(entry.barrel()).set(entry.slot());
        pages += entry.pages(); chars += entry.chars();
    }

    public Entry remove(String key) {
        Entry old = entries.remove(key);
        if (old != null) release(old);
        return old;
    }

    private void release(Entry e) {
        used.get(e.barrel()).clear(e.slot());
        pages -= e.pages(); chars -= e.chars();
    }

    /** First free {barrel, slot} in barrel order, or null when every slot is used. */
    public int[] firstFree() {
        for (int b = 0; b < used.size(); b++) {
            int s = used.get(b).nextClearBit(0);
            if (s < slotsPerBarrel) return new int[] {b, s};
        }
        return null;
    }

    public boolean isUsed(int barrel, int slot) { return used.get(barrel).get(slot); }
}
