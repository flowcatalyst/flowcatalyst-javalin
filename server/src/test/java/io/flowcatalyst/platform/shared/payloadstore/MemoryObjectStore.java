package io.flowcatalyst.platform.shared.payloadstore;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/// Objects in memory, for tests: copies in and out, a count of reads and writes, and the two
/// mutations a test of a damaged or missing object needs.
final class MemoryObjectStore implements ObjectStore {

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicInteger gets = new AtomicInteger();
    final AtomicInteger puts = new AtomicInteger();

    @Override
    public void put(String key, byte[] data) {
        ObjectStore.requireKey(key);
        puts.incrementAndGet();
        objects.put(key, data.clone());
    }

    @Override
    public Range getRange(String key, long offset, long length) {
        gets.incrementAndGet();
        byte[] obj = objects.get(key);
        if (obj == null) {
            return new Range.NotFound(key);
        }
        if (offset < 0 || length <= 0 || offset >= obj.length) {
            return new Range.Bytes(new byte[0]);
        }
        int end = (int) Math.min(offset + length, obj.length);
        return new Range.Bytes(java.util.Arrays.copyOfRange(obj, (int) offset, end));
    }

    byte[] object(String key) {
        return objects.get(key).clone();
    }

    void delete(String key) {
        objects.remove(key);
    }

    void overwrite(String key, byte[] data) {
        objects.put(key, data.clone());
    }

    List<String> keys() {
        return List.copyOf(objects.keySet());
    }

    @Override
    public StoreKind kind() {
        return StoreKind.MEMORY;
    }

    @Override
    public String location() {
        return "";
    }

    /// Like Go's memory store: no start-up check, nothing recorded.
    @Override
    public StartupCheck startupCheck() {
        return new StartupCheck.Unproven();
    }
}
