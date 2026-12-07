package cache;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Single-threaded byte store with monotonic expiration and logical LRU limits. */
public final class Store {
    public static final int MAX_KEY = 1024;
    public static final int MAX_VALUE = 1024 * 1024;
    public static final int ENTRY_OVERHEAD = 64;

    private final long maxBytes;
    private final LongSupplier clockNanos;
    /** Access-order map: iteration order follows get()/put(), so first entry is LRU. */
    private final LinkedHashMap<Bytes, byte[]> data = new LinkedHashMap<>(16, 0.75f, true);
    /** Insertion-order map; sweep() rotates entries to the end to approximate a round-robin. */
    private final LinkedHashMap<Bytes, Long> deadlinesNanos = new LinkedHashMap<>();
    private long usedBytes = 0;

    public Store() {
        this(16 * 1024 * 1024, System::nanoTime);
    }

    public Store(long maxBytes) {
        this(maxBytes, System::nanoTime);
    }

    public Store(long maxBytes, LongSupplier clockNanos) {
        if (maxBytes <= 0) throw new IllegalArgumentException("max_bytes must be positive");
        this.maxBytes = maxBytes;
        this.clockNanos = clockNanos;
    }

    public long usedBytes() { return usedBytes; }
    public int size() { return data.size(); }
    public LinkedHashMap<Bytes, Long> deadlines() { return deadlinesNanos; }
    public LinkedHashMap<Bytes, byte[]> data() { return data; }

    public int delete(Bytes key) {
        byte[] value = data.remove(key);
        deadlinesNanos.remove(key);
        if (value == null) return 0;
        usedBytes -= key.length() + value.length + ENTRY_OVERHEAD;
        return 1;
    }

    public boolean exists(Bytes key) {
        Long deadline = deadlinesNanos.get(key);
        if (deadline != null && deadline <= clockNanos.getAsLong()) {
            delete(key);
        }
        return data.containsKey(key);
    }

    public byte[] get(Bytes key) {
        if (!exists(key)) return null;
        return data.get(key); // access-order updates LRU position
    }

    public void sweep() { sweep(-1); }

    public void sweep(int limit) {
        int count = (limit < 0) ? deadlinesNanos.size() : Math.min(limit, deadlinesNanos.size());
        long now = clockNanos.getAsLong();
        for (int i = 0; i < count; i++) {
            Iterator<Map.Entry<Bytes, Long>> it = deadlinesNanos.entrySet().iterator();
            if (!it.hasNext()) break;
            Map.Entry<Bytes, Long> head = it.next();
            Bytes key = head.getKey();
            long deadline = head.getValue();
            it.remove();
            if (deadline <= now) {
                delete(key);
            } else {
                deadlinesNanos.put(key, deadline);
            }
        }
    }

    /** condition: null, "NX", or "XX". Returns false when NX/XX blocks the write. */
    public boolean set(Bytes key, byte[] value, Long ttlMs, String condition) {
        if (key.length() > MAX_KEY || value.length > MAX_VALUE) {
            throw new IllegalArgumentException("key or value exceeds limit");
        }
        long cost = key.length() + value.length + ENTRY_OVERHEAD;
        if (cost > maxBytes) throw new IllegalArgumentException("item exceeds logical memory budget");
        boolean present = exists(key);
        if (("NX".equals(condition) && present) || ("XX".equals(condition) && !present)) return false;
        sweep();
        delete(key);
        while (usedBytes + cost > maxBytes) {
            delete(data.keySet().iterator().next());
        }
        data.put(key, value);
        usedBytes += cost;
        if (ttlMs != null) {
            deadlinesNanos.put(key, clockNanos.getAsLong() + ttlMs * 1_000_000L);
        }
        return true;
    }

    public int expire(Bytes key, long ttlMs) {
        if (!exists(key)) return 0;
        if (ttlMs <= 0) {
            delete(key);
        } else {
            deadlinesNanos.put(key, clockNanos.getAsLong() + ttlMs * 1_000_000L);
        }
        return 1;
    }

    public long ttl(Bytes key, boolean milliseconds) {
        if (!exists(key)) return -2;
        Long deadline = deadlinesNanos.get(key);
        if (deadline == null) return -1;
        long remainingNanos = deadline - clockNanos.getAsLong();
        if (remainingNanos < 0) remainingNanos = 0;
        return milliseconds ? remainingNanos / 1_000_000L : remainingNanos / 1_000_000_000L;
    }

    public int persist(Bytes key) {
        if (!exists(key) || !deadlinesNanos.containsKey(key)) return 0;
        deadlinesNanos.remove(key);
        return 1;
    }

    public void clear() {
        data.clear();
        deadlinesNanos.clear();
        usedBytes = 0;
    }
}
