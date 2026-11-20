package io.flowcatalyst.platform.shared.payloadstore;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/// A store that refuses every write and read, counting the calls.
final class FailingObjectStore implements ObjectStore {

    final AtomicInteger puts = new AtomicInteger();
    final AtomicInteger gets = new AtomicInteger();

    @Override
    public void put(String key, byte[] data) throws IOException {
        puts.incrementAndGet();
        throw new IOException("connection refused");
    }

    @Override
    public Range getRange(String key, long offset, long length) throws IOException {
        gets.incrementAndGet();
        throw new IOException("timeout");
    }

    @Override
    public StoreKind kind() {
        return StoreKind.MEMORY;
    }

    @Override
    public String location() {
        return "";
    }

    /// No start-up check: it fails only the operations it is asked for.
    @Override
    public StartupCheck startupCheck() {
        return new StartupCheck.Unproven();
    }
}
