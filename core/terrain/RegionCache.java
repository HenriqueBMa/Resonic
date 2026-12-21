package core.terrain;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe cache of generated regions.
 *
 * - Two threads asking for the same missing region: the first generates it,
 *   the second waits on the same future. A region is never generated twice
 *   concurrently.
 * - Generation runs on the calling thread (a worldgen worker), outside any
 *   map lock, so other regions stay accessible meanwhile.
 * - At most {@code capacity} regions are kept; the least recently used one is
 *   dropped. A dropped region that is needed again is simply regenerated and,
 *   being a pure function, comes out identical.
 */
final class RegionCache {
    private static final class Entry {
        final CompletableFuture<Region> future = new CompletableFuture<>();
        volatile long lastUsed;
    }

    private final ConcurrentHashMap<Long, Entry> map = new ConcurrentHashMap<>();
    private final long seed;
    private final WorldSettings settings;
    private final int capacity;
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
    /** Regions kept whatever the capacity (pin), with how many holders each. */
    private final ConcurrentHashMap<Long, Integer> pinned = new ConcurrentHashMap<>();

    RegionCache(long seed, WorldSettings settings, int capacity) {
        this.seed = seed;
        this.settings = settings;
        this.capacity = capacity;
    }

    Region get(int rx, int rz) {
        long key = ((long) rx << 32) | (rz & 0xFFFFFFFFL);
        Entry e = map.get(key);
        if (e == null) {
            Entry fresh = new Entry();
            e = map.putIfAbsent(key, fresh);
            if (e == null) {
                e = fresh;
                try {
                    fresh.future.complete(RegionGenerator.generate(seed, settings, rx, rz));
                } catch (Throwable t) {
                    map.remove(key, fresh);
                    fresh.future.completeExceptionally(t);
                    throw t;
                }
                evictIfNeeded(key);
            }
        }
        e.lastUsed = clock.incrementAndGet();
        return e.future.join();
    }

    /** Keeps region (rx, rz) once made until unpin (for a map that reads many regions: ParamMap). */
    void pin(int rx, int rz) {
        pinned.merge(((long) rx << 32) | (rz & 0xFFFFFFFFL), 1, Integer::sum);
    }

    void unpin(int rx, int rz) {
        pinned.computeIfPresent(((long) rx << 32) | (rz & 0xFFFFFFFFL), (k, c) -> c > 1 ? c - 1 : null);
        evictIfNeeded(Long.MIN_VALUE);
    }

    private synchronized void evictIfNeeded(long justAdded) {
        while (true) {
            int held = 0;
            for (Long k : map.keySet()) if (pinned.containsKey(k)) held++;
            if (map.size() - held <= capacity) return;
            Long oldest = null;
            long best = Long.MAX_VALUE;
            for (java.util.Map.Entry<Long, Entry> me : map.entrySet()) {
                // Never evict the entry just added or one still being generated.
                if (me.getKey() == justAdded || !me.getValue().future.isDone() || pinned.containsKey(me.getKey())) continue;
                if (me.getValue().lastUsed < best) { best = me.getValue().lastUsed; oldest = me.getKey(); }
            }
            if (oldest == null) return;
            map.remove(oldest);
        }
    }
}
