package io.github.minecraftdb;

import java.time.Instant;
import java.util.*;

/**
 * An import apply that runs in small batches on the server thread. Bukkit-free so batching is unit tested.
 * Re-running the same import is idempotent with skip-existing (the default): already written keys are skipped.
 */
public final class ImportJob {
    /** World operations used by a job. All calls happen on the server thread. */
    public interface Ops {
        /** Current version of the key, or null when the key does not exist. */
        Long version(String key);
        boolean hasFreeSlot();
        /** Places one more barrel for the table. Throws ApiException when capacity is exhausted. */
        void allocateBarrel();
        void write(String key, String value, long nextVersion);
    }
    public enum State { queued, running, done, failed }

    public final String id, table;
    public final boolean overwrite;
    private final List<Map.Entry<String, String>> entries;
    private State state = State.queued;
    private int position, inserted, updated, skipped, newBarrels;
    private String error;
    private final String createdAt = Instant.now().toString();
    private String finishedAt;

    public ImportJob(String id, String table, LinkedHashMap<String, String> records, boolean overwrite) {
        this.id = id; this.table = table; this.overwrite = overwrite;
        this.entries = new ArrayList<>(records.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue())).toList());
    }

    public State state() { return state; }
    public boolean finished() { return state == State.done || state == State.failed; }

    /**
     * Performs at most {@code budget} world operations (book writes and barrel placements).
     * Skips are cheap index lookups and are bounded separately so one tick never loops over the whole input.
     */
    public void step(int budget, Ops ops) {
        if (finished()) return;
        state = State.running;
        int work = 0, lookups = 0, maxLookups = Math.max(64, budget * 32);
        try {
            while (position < entries.size() && work < budget && lookups++ < maxLookups) {
                Map.Entry<String, String> entry = entries.get(position);
                Long current = ops.version(entry.getKey());
                if (current != null && !overwrite) { skipped++; position++; continue; }
                if (current == null && !ops.hasFreeSlot()) { ops.allocateBarrel(); newBarrels++; work++; continue; }
                ops.write(entry.getKey(), entry.getValue(), current == null ? 1 : current + 1);
                if (current == null) inserted++; else updated++;
                position++; work++;
            }
            if (position >= entries.size()) finish(State.done, null);
        } catch (RuntimeException e) {
            finish(State.failed, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    public void fail(String message) { if (!finished()) finish(State.failed, message); }

    private void finish(State state, String error) {
        this.state = state; this.error = error; this.finishedAt = Instant.now().toString();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job_id", id); out.put("table", table); out.put("state", state.name()); out.put("overwrite", overwrite);
        out.put("processed", position); out.put("total", entries.size());
        out.put("inserted", inserted); out.put("updated", updated); out.put("skipped", skipped); out.put("new_barrels", newBarrels);
        out.put("error", error); out.put("created_at", createdAt); out.put("finished_at", finishedAt);
        return out;
    }
}
