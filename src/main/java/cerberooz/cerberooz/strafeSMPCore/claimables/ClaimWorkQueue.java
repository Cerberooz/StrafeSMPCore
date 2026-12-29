package cerberooz.cerberooz.strafeSMPCore.claimables;

import java.util.ArrayDeque;
import java.util.function.LongSupplier;

/** Main-thread dispatch budget, independent from background journal throughput. */
final class ClaimWorkQueue {
    private final ArrayDeque<Runnable> ready = new ArrayDeque<>();

    boolean add(Runnable work, int maximum) {
        if (ready.size() >= maximum) return false;
        ready.addLast(work);
        return true;
    }

    void tick(int maximum, long budget, LongSupplier clock) {
        long start = clock.getAsLong();
        int count = 0;
        while (!ready.isEmpty()
                && count < maximum
                && (count == 0 || clock.getAsLong() - start < budget)) {
            ready.removeFirst().run();
            count++;
        }
    }

    int size() {
        return ready.size();
    }

    void clear() {
        ready.clear();
    }
}
