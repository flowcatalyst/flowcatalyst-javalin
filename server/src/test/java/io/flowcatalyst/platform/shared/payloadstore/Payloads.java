package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

/// Shared fixtures of the payload store's tests.
final class Payloads {

    /// The clock of a write: one minute before midnight UTC, so a segment's date is the
    /// write's, never the owner's.
    static final Instant NOW = Instant.parse("2026-11-20T23:59:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private Payloads() {
    }

    /// An `n`-byte JSON-ish payload that differs by seed.
    static byte[] payloadOf(int n, int seed) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) ('a' + seed % 26));
        if (n >= 2) {
            b[0] = '"';
            b[n - 1] = '"';
        }
        return b;
    }

    static PayloadService service(PayloadConfig config, ObjectStore store) {
        return PayloadService.withStore(config, store, CLOCK, Tsid::generate);
    }

    static PayloadConfig config() {
        return PayloadConfig.defaults();
    }

    static PayloadConfig withSwitch(PayloadConfig c, boolean on) {
        return new PayloadConfig(c.store(), c.offloadMinBytes(), c.inlineMaxBytes(), c.maxBytes(), c.codec(),
                c.cacheBytes(), on, c.ingestBatchMaxBytes());
    }

    static PayloadConfig withThreshold(PayloadConfig c, long threshold) {
        return new PayloadConfig(c.store(), threshold, c.inlineMaxBytes(), c.maxBytes(), c.codec(),
                c.cacheBytes(), c.tableWrites(), c.ingestBatchMaxBytes());
    }

    static PayloadConfig withLimits(PayloadConfig c, long inlineMax, long max) {
        return new PayloadConfig(c.store(), c.offloadMinBytes(), inlineMax, max, c.codec(),
                c.cacheBytes(), c.tableWrites(), c.ingestBatchMaxBytes());
    }

    static PayloadConfig withCodec(PayloadConfig c, PayloadCodec codec) {
        return new PayloadConfig(c.store(), c.offloadMinBytes(), c.inlineMaxBytes(), c.maxBytes(), codec,
                c.cacheBytes(), c.tableWrites(), c.ingestBatchMaxBytes());
    }

    static PayloadConfig withCache(PayloadConfig c, long cacheBytes) {
        return new PayloadConfig(c.store(), c.offloadMinBytes(), c.inlineMaxBytes(), c.maxBytes(), c.codec(),
                cacheBytes, c.tableWrites(), c.ingestBatchMaxBytes());
    }

    /// The row as a reader would select it.
    static StoredPayload stored(PayloadRow row) {
        return StoredPayload.of(row.id(), row.dataColumn(), row.refColumn(), row.size());
    }

    static <T, E> T ok(Result<T, E> r) {
        return switch (r) {
            case Result.Ok<T, E>(T v) -> v;
            case Result.Err<T, E>(E e) -> throw new AssertionError("expected Ok, got " + e);
        };
    }

    static <T, E> E err(Result<T, E> r) {
        return switch (r) {
            case Result.Ok<T, E>(T v) -> throw new AssertionError("expected Err, got " + v);
            case Result.Err<T, E>(E e) -> e;
        };
    }
}
