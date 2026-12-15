package io.github.minecraftdb;

import java.util.*;

/** Batching, idempotency and failure behaviour of import jobs without Bukkit. */
public final class ImportJobTest {
    private static int checks;
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }

    static final class FakeWorld implements ImportJob.Ops {
        final Map<String, Long> versions = new HashMap<>();
        final Map<String, String> values = new HashMap<>();
        int capacity, maxBarrels = 64, barrels = 1, ops, writes;
        FakeWorld(int capacity) { this.capacity = capacity; }
        public Long version(String key) { return versions.get(key); }
        public boolean hasFreeSlot() { return versions.size() < capacity; }
        public void allocateBarrel() {
            if (barrels >= maxBarrels) throw new RestApi.ApiException(409, "table_full", "Table reached the barrel limit.");
            barrels++; capacity += 27; ops++;
        }
        public void write(String key, String value, long nextVersion) { versions.put(key, nextVersion); values.put(key, value); ops++; writes++; }
    }

    static LinkedHashMap<String, String> records(int n, String prefix) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) out.put(prefix + i, "value " + i + " Grüße 📚");
        return out;
    }

    public static void main(String[] args) {
        // Batching: never more than the budget of world operations per tick, barrel placement counts as one.
        FakeWorld world = new FakeWorld(10);
        ImportJob job = new ImportJob("a1", "t", records(60, "k"), false);
        check(job.state() == ImportJob.State.queued, "new job is queued");
        int ticks = 0;
        while (!job.finished()) {
            int before = world.ops;
            job.step(5, world);
            check(world.ops - before <= 5, "batch budget respected");
            check(++ticks < 100, "job terminates");
        }
        Map<String, Object> s = job.snapshot();
        check(job.state() == ImportJob.State.done, "job done");
        check(s.get("inserted").equals(60) && s.get("processed").equals(60) && s.get("total").equals(60), "all inserted");
        check(s.get("new_barrels").equals(2) && world.barrels == 3, "barrels allocated on demand");
        check(world.values.get("k59").equals("value 59 Grüße 📚"), "value passed unchanged");
        check(ticks >= 62 / 5, "work was spread over ticks");

        // Idempotent resume: running the same import again skips everything and writes nothing.
        int writes = world.writes;
        ImportJob again = new ImportJob("a2", "t", records(60, "k"), false);
        while (!again.finished()) again.step(5, world);
        check(world.writes == writes && again.snapshot().get("skipped").equals(60), "re-run skips existing keys");

        // Overwrite bumps versions of existing keys and inserts the rest.
        LinkedHashMap<String, String> mixed = records(3, "k");
        mixed.put("fresh", "new");
        ImportJob over = new ImportJob("a3", "t", mixed, true);
        while (!over.finished()) over.step(8, world);
        check(world.versions.get("k0") == 2 && world.versions.get("fresh") == 1, "overwrite increments, insert starts at 1");
        check(over.snapshot().get("updated").equals(3) && over.snapshot().get("inserted").equals(1), "overwrite counters");

        // Skips are bounded per tick so a huge already-imported input never stalls one tick.
        FakeWorld big = new FakeWorld(100000);
        for (int i = 0; i < 5000; i++) big.versions.put("x" + i, 1L);
        ImportJob skips = new ImportJob("a4", "t", records(5000, "x"), false);
        skips.step(1, big);
        int processed = (Integer) skips.snapshot().get("processed");
        check(processed > 0 && processed <= 64, "skip lookups bounded per tick: " + processed);

        // Failure: capacity exhausted mid-job leaves a failed job with progress and an error, earlier writes stay.
        FakeWorld full = new FakeWorld(27);
        full.maxBarrels = 1;
        ImportJob failing = new ImportJob("a5", "t", records(30, "f"), false);
        while (!failing.finished()) failing.step(10, full);
        Map<String, Object> f = failing.snapshot();
        check(failing.state() == ImportJob.State.failed && String.valueOf(f.get("error")).contains("barrel limit"), "failure reported");
        check(f.get("inserted").equals(27) && f.get("processed").equals(27) && f.get("finished_at") != null, "progress kept on failure");
        failing.step(10, full);
        check(failing.state() == ImportJob.State.failed, "finished job does not restart");

        ImportJob stopped = new ImportJob("a6", "t", records(3, "s"), false);
        stopped.fail("Server stopped");
        check(stopped.state() == ImportJob.State.failed && "Server stopped".equals(stopped.snapshot().get("error")), "explicit fail");
        System.out.println("ImportJob: all " + checks + " checks passed (batch budget, barrel allocation, idempotent resume, overwrite, bounded skips, failure).");
    }
}
