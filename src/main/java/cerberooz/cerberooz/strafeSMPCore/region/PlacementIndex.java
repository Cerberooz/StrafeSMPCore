package cerberooz.cerberooz.strafeSMPCore.region;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import org.bukkit.NamespacedKey;

/** A loaded chunk's expiring placements, ordered by deadline. Chunk PDC remains authoritative. */
final class PlacementIndex {
    record Entry(int position, long expiry) {}

    private final Map<Integer, Entry> byPosition = new HashMap<>();
    private final NavigableSet<Entry> byExpiry = new TreeSet<>(
            Comparator.comparingLong(Entry::expiry).thenComparingInt(Entry::position));
    private Iterator<NamespacedKey> undiscovered;

    PlacementIndex(Iterator<NamespacedKey> undiscovered) { this.undiscovered = undiscovered; }

    boolean discovering() { return undiscovered != null; }

    NamespacedKey nextKey() {
        if (undiscovered.hasNext()) return undiscovered.next();
        undiscovered = null;
        return null;
    }

    void put(int position, long expiry) {
        Entry previous = byPosition.remove(position);
        if (previous != null) byExpiry.remove(previous);
        if (expiry <= 0) return;
        Entry next = new Entry(position, expiry);
        byPosition.put(position, next);
        byExpiry.add(next);
    }

    long firstExpiry() { return byExpiry.isEmpty() ? Long.MAX_VALUE : byExpiry.first().expiry(); }

    Entry next(Entry previous, long cutoff) {
        if (byExpiry.isEmpty()) return null;
        Entry candidate = previous == null ? byExpiry.first() : byExpiry.higher(previous);
        return candidate != null && candidate.expiry() <= cutoff ? candidate : null;
    }
}
