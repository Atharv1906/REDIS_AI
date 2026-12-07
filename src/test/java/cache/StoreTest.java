package cache;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class StoreTest {
    private long now = 100_000_000_000L; // nanos
    private Store make() { return new Store(16L * 1024 * 1024, () -> now); }
    private Store make(long maxBytes) { return new Store(maxBytes, () -> now); }
    private static Bytes k(String s) { return Bytes.ofString(s); }
    private static byte[] v(String s) { return s.getBytes(); }

    @Test
    void expirationPersistAndReplacement() {
        Store store = make();
        assertEquals(-2, store.ttl(k("k"), false));
        store.set(k("k"), v("v"), 2000L, null);
        assertEquals(2, store.ttl(k("k"), false));
        assertEquals(2000, store.ttl(k("k"), true));
        now += 1_000_000_000L;
        assertEquals(1, store.persist(k("k")));
        now += 5_000_000_000L;
        assertArrayEquals(v("v"), store.get(k("k")));
        assertEquals(-1, store.ttl(k("k"), false));
        assertEquals(0, store.persist(k("k")));
        assertEquals(1, store.expire(k("k"), 100));
        store.set(k("k"), v("new"), null, null);
        assertEquals(-1, store.ttl(k("k"), false));
        store.expire(k("k"), 100);
        now += 1_000_000_000L;
        assertNull(store.get(k("k")));
        assertEquals(0, store.usedBytes());
        assertEquals(0, store.expire(k("missing"), 1000));
        store.set(k("k"), v("v"), null, null);
        assertEquals(1, store.expire(k("k"), 0));
        assertNull(store.get(k("k")));
    }

    @Test
    void lruAccountingAndConditionals() {
        long unit = Store.ENTRY_OVERHEAD + 2;
        Store store = make(unit * 2);
        store.set(k("a"), v("1"), null, null);
        store.set(k("b"), v("2"), null, null);
        assertFalse(store.set(k("a"), v("3"), null, "NX"));
        assertFalse(store.set(k("c"), v("3"), null, "XX"));
        assertEquals(unit * 2, store.usedBytes());
        assertArrayEquals(v("1"), store.get(k("a")));
        store.set(k("c"), v("3"), null, null);
        assertNull(store.get(k("b")));
        assertArrayEquals(v("1"), store.get(k("a")));
        store.set(k("a"), v(""), null, null);
        assertEquals(unit * 2 - 1, store.usedBytes());
        assertEquals(1, store.delete(k("a")));
        assertEquals(0, store.delete(k("a")));
        store.clear();
        assertEquals(0, store.usedBytes());
        assertTrue(store.deadlines().isEmpty());
    }

    @Test
    void oversizedWritePreservesOldValue() {
        Store store = new Store(100, () -> now);
        store.set(k("k"), v("old"), null, null);
        byte[] huge = new byte[100];
        assertThrows(IllegalArgumentException.class,
                () -> store.set(k("k"), huge, null, null));
        byte[] bigKey = new byte[Store.MAX_KEY + 1];
        assertThrows(IllegalArgumentException.class,
                () -> store.set(new Bytes(bigKey), v("v"), null, null));
        byte[] bigVal = new byte[Resp.MAX_BULK + 1];
        assertThrows(IllegalArgumentException.class,
                () -> store.set(k("k"), bigVal, null, null));
        assertArrayEquals(v("old"), store.get(k("k")));
    }

    @Test
    void expiredEntriesRemovedBeforeLiveEviction() {
        long cap = (Store.ENTRY_OVERHEAD + 2L) * 2;
        Store store = new Store(cap, () -> now);
        store.set(k("a"), v("1"), null, null);
        store.set(k("b"), v("2"), 100L, null);
        now += 1_000_000_000L;
        store.set(k("c"), v("3"), null, null);
        assertArrayEquals(v("1"), store.get(k("a")));
        assertArrayEquals(v("3"), store.get(k("c")));
        assertNull(store.get(k("b")));
    }

    @Test
    void boundedSweepEventuallyVisitsEveryDeadline() {
        Store store = make();
        for (int i = 0; i < 300; i++) {
            store.set(Bytes.ofString(Integer.toString(i)), v("v"), 1000L, null);
        }
        now += 2_000_000_000L;
        store.sweep(128);
        assertEquals(172, store.size());
        store.sweep(128);
        store.sweep(128);
        assertEquals(0, store.usedBytes());
    }
}
