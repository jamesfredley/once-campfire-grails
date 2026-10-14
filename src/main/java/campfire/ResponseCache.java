package campfire;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Bounded cache of finished HTML and its gzip form.
 * A database epoch change drops every entry, because none of them can be served again.
 * Hits do not take the lock; admission and eviction do.
 */
public final class ResponseCache {
    private static final int OVERHEAD = 256;

    private final int budget;
    private final int maxEntry;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final AtomicInteger bytes = new AtomicInteger();
    private volatile Generation generation = new Generation(Long.MIN_VALUE, Long.MIN_VALUE);

    public ResponseCache(int megabytes) {
        long bytesBudget = megabytes <= 0 ? 0 : Math.min(megabytes, 1024) * 1024L * 1024L;
        this.budget = (int) Math.min(bytesBudget, Integer.MAX_VALUE);
        this.maxEntry = this.budget / 8;
    }

    public boolean enabled() {
        return budget > 0;
    }

    public Page get(String key, Epoch epoch) {
        if (budget == 0) {
            misses.increment();
            return null;
        }
        Generation current = generation(epoch);
        Page page = current.pages.get(key);
        if (page == null) {
            misses.increment();
            return null;
        }
        hits.increment();
        return page;
    }

    public void put(String key, Epoch epoch, Page page) {
        if (budget == 0 || page.raw.length > maxEntry || key.length() > 8192) {
            return;
        }
        int cost = cost(page);
        synchronized (this) {
            Generation current = generation;
            if (!current.matches(epoch)) {
                return;
            }
            Page previous = current.pages.put(key, page);
            if (previous != null) {
                bytes.addAndGet(-cost(previous));
            }
            bytes.addAndGet(cost);
            evict(current);
        }
    }

    public String stats() {
        Generation current = generation;
        return "hits=" + hits.sum()
                + " misses=" + misses.sum()
                + " entries=" + current.pages.size()
                + " bytes=" + bytes.get()
                + " budget=" + budget;
    }

    private Generation generation(Epoch epoch) {
        Generation current = generation;
        if (current.matches(epoch)) {
            return current;
        }
        synchronized (this) {
            current = generation;
            if (current.matches(epoch)) {
                return current;
            }
            current = new Generation(epoch.dataVersion(), epoch.writes());
            generation = current;
            bytes.set(0);
            return current;
        }
    }

    private void evict(Generation current) {
        if (bytes.get() <= budget) {
            return;
        }
        Iterator<Map.Entry<String, Page>> iterator = current.pages.entrySet().iterator();
        while (bytes.get() > budget && iterator.hasNext()) {
            bytes.addAndGet(-cost(iterator.next().getValue()));
            iterator.remove();
        }
    }

    private static int cost(Page page) {
        return page.raw.length + page.gzip.length + OVERHEAD;
    }

    private static final class Generation {
        final long dataVersion;
        final long writes;
        final ConcurrentHashMap<String, Page> pages = new ConcurrentHashMap<>();

        Generation(long dataVersion, long writes) {
            this.dataVersion = dataVersion;
            this.writes = writes;
        }

        boolean matches(Epoch epoch) {
            return dataVersion == epoch.dataVersion() && writes == epoch.writes();
        }
    }
}
