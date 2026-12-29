package cerberooz.cerberooz.strafeSMPCore.region;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

import static cerberooz.cerberooz.strafeSMPCore.region.RegionStorage.Id;

/** Main-thread-only deadlines for loaded chunks. Replacements never leave stale queue entries. */
final class DecaySchedule {
    record Entry(Id region, long chunk, long expiry) {}

    private final Map<Id, Map<Long, Entry>> byRegion = new HashMap<>();
    private final NavigableSet<Entry> ordered = new TreeSet<>(Comparator.comparingLong(Entry::expiry)
            .thenComparing(e -> e.region().world())
            .thenComparing(e -> e.region().region())
            .thenComparingLong(Entry::chunk));

    void put(Id region, long chunk, long expiry) {
        var chunks = byRegion.computeIfAbsent(region, ignored -> new HashMap<>());
        Entry previous = chunks.get(chunk);
        if (previous != null && previous.expiry() == expiry) return;
        Entry next = new Entry(region, chunk, expiry);
        chunks.put(chunk, next);
        if (previous != null) ordered.remove(previous);
        ordered.add(next);
    }

    void discover(Id region, long chunk) {
        var chunks = byRegion.get(region);
        if (chunks == null || !chunks.containsKey(chunk)) put(region, chunk, 0);
    }

    void remove(Id region, long chunk) {
        var chunks = byRegion.get(region);
        if (chunks == null) return;
        Entry previous = chunks.remove(chunk);
        if (previous != null) ordered.remove(previous);
        if (chunks.isEmpty()) byRegion.remove(region);
    }

    void removeRegion(Id region) {
        var chunks = byRegion.remove(region);
        if (chunks != null) chunks.values().forEach(ordered::remove);
    }

    boolean containsRegion(Id region) { return byRegion.containsKey(region); }

    Entry next(Entry previous, long now) {
        Entry entry = previous == null ? (ordered.isEmpty() ? null : ordered.first()) : ordered.higher(previous);
        return entry != null && entry.expiry() <= now ? entry : null;
    }

    int size() { return ordered.size(); }

    void clear() { byRegion.clear(); ordered.clear(); }
}
