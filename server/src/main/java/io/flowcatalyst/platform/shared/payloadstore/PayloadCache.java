package io.flowcatalyst.platform.shared.payloadstore;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/// Resolved offloaded payloads by payload id (a payload row never changes), least recently
/// used out, bounded by the sum of their lengths (`FC_PAYLOAD_CACHE_BYTES`; 0 disables
/// it), so the jobs of one event and a retry share one read of the store. A payload longer
/// than an eighth of the bound is not cached. It keeps its own copies: what it is given
/// and what it returns may be changed by the caller. Payloads kept in the database are
/// never cached; they come with their row.
///
/// Safe for concurrent use from virtual threads.
final class PayloadCache {

    private final long maxBytes;
    private final long maxEntry;
    /// Guards [#entries] and [#used]; held only for map operations and copies, never
    /// across I/O.
    private final ReentrantLock lock = new ReentrantLock();
    /// Access order: the least recently used entry first.
    private final LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long used;

    PayloadCache(long maxBytes) {
        this.maxBytes = Math.max(0, maxBytes);
        this.maxEntry = this.maxBytes / 8;
    }

    boolean enabled() {
        return maxBytes > 0;
    }

    /// A copy of the payload cached under `id`.
    Optional<byte[]> get(String id) {
        if (!enabled()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            byte[] b = entries.get(id);
            return b == null ? Optional.empty() : Optional.of(b.clone());
        } finally {
            lock.unlock();
        }
    }

    /// Caches a copy of `data` under `id`, evicting the least recently used payloads until
    /// it fits. Larger than an eighth of the bound: not cached.
    void put(String id, byte[] data) {
        long n = data.length;
        if (!enabled() || n > maxEntry) {
            return;
        }
        byte[] copy = data.clone();
        lock.lock();
        try {
            if (entries.containsKey(id)) {
                return; // a payload row never changes, so what is cached is current
            }
            Iterator<Map.Entry<String, byte[]>> oldest = entries.entrySet().iterator();
            while (used + n > maxBytes && oldest.hasNext()) {
                used -= oldest.next().getValue().length;
                oldest.remove();
            }
            entries.put(id, copy);
            used += n;
        } finally {
            lock.unlock();
        }
    }

    /// The cached bytes: for tests.
    long usedBytes() {
        lock.lock();
        try {
            return used;
        } finally {
            lock.unlock();
        }
    }

    /// The cached entries: for tests.
    int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }
}
