package io.flowcatalyst.platform.shared.payloadstore;

import org.jooq.DSLContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;

/// The payload store's fixtures for the readers' and writers' tests in other packages
/// (events, dispatch jobs, delivery, ingest, the platform sink, the stream): a service over
/// an in-memory store that counts its reads, one over a store that fails every call, the
/// `msg_payloads` rows a writer would have inserted, and ([#writes]) a service with the
/// writers' switch and limits a writer's test chooses, over a store of its choice.
public final class PayloadFixtures {

    private PayloadFixtures() {
    }

    /// The default threshold: a payload longer than this is offloaded when a store is set.
    public static final int OFFLOAD_MIN_BYTES = (int) PayloadConfig.DEFAULT_OFFLOAD_MIN_BYTES;

    /// A payload service over an in-memory store with the default configuration (so a
    /// payload over [#OFFLOAD_MIN_BYTES] is offloaded) and no cache, so every read of an
    /// offloaded payload reaches the store and is counted.
    public static final class Memory {
        private final MemoryObjectStore store = new MemoryObjectStore();
        private final PayloadService service = Payloads.service(Payloads.withCache(PayloadConfig.defaults(), 0), store);

        public PayloadService service() {
            return service;
        }

        /// Range reads the store has answered.
        public int reads() {
            return store.gets.get();
        }

        /// Removes the object an offloaded row points at: the payload becomes missing.
        public void deleteObjectOf(PayloadRow row) {
            store.delete(((PayloadRow.Content.Offloaded) row.content()).ref().key());
        }
    }

    public static Memory memory() {
        return new Memory();
    }

    /// A service whose store refuses every write and read (reads are store unavailable).
    public static final class Failing {
        private final FailingObjectStore store = new FailingObjectStore();
        private final PayloadService service = Payloads.service(Payloads.withCache(PayloadConfig.defaults(), 0), store);

        public PayloadService service() {
            return service;
        }

        /// Reads attempted.
        public int reads() {
            return store.gets.get();
        }
    }

    public static Failing failing() {
        return new Failing();
    }

    /// How [Flaky] answers a read after its first.
    public enum AfterFirstRead {
        /// Every read answers.
        ANSWER,
        /// The store fails (a read is store unavailable).
        FAIL,
        /// The object is not there (a read is missing).
        GONE
    }

    /// A service over an in-memory store (no cache) whose first range read always answers and
    /// whose later reads answer as [Flaky#afterFirstRead] says: for a test of a second
    /// resolution of one payload (the stale-claim takeover reads it before the claim and again
    /// after).
    public static final class Flaky {
        private final MemoryObjectStore memory = new MemoryObjectStore();
        private final AtomicReference<AfterFirstRead> after = new AtomicReference<>(AfterFirstRead.ANSWER);
        private final AtomicInteger reads = new AtomicInteger();
        private final PayloadService service = Payloads.service(Payloads.withCache(PayloadConfig.defaults(), 0),
                new ObjectStore() {
                    @Override
                    public void put(String key, byte[] data) {
                        memory.put(key, data);
                    }

                    @Override
                    public Range getRange(String key, long offset, long length) throws IOException {
                        boolean first = reads.getAndIncrement() == 0;
                        if (!first) {
                            switch (after.get()) {
                                case ANSWER -> {
                                }
                                case FAIL -> throw new IOException("connection reset");
                                case GONE -> {
                                    return new Range.NotFound(key);
                                }
                            }
                        }
                        return memory.getRange(key, offset, length);
                    }

                    @Override
                    public StoreKind kind() {
                        return StoreKind.MEMORY;
                    }

                    @Override
                    public String location() {
                        return "";
                    }

                    @Override
                    public StartupCheck startupCheck() {
                        return new StartupCheck.Unproven();
                    }
                });

        public PayloadService service() {
            return service;
        }

        /// How reads after the first answer from now on.
        public void afterFirstRead(AfterFirstRead how) {
            after.set(how);
        }

        /// Range reads asked for, answered or not.
        public int reads() {
            return reads.get();
        }
    }

    public static Flaky flaky() {
        return new Flaky();
    }

    /// The store behind [#writes].
    public enum Store {
        /// In memory, counting reads and writes.
        MEMORY,
        /// Refuses every write and read, counting them.
        FAILING,
        /// None configured: nothing is offloaded.
        NONE
    }

    /// A payload service for a writer's test: the switch, the store, the threshold and the
    /// inline and largest maximums given, the default codec, no cache (every read of an
    /// offloaded payload reaches the store). An invalid combination throws, as at start-up.
    public static final class Writes {
        private final MemoryObjectStore memory;
        private final FailingObjectStore failing;
        private final PayloadService service;

        private Writes(boolean tableWrites, Store store, long offloadMinBytes, long inlineMaxBytes, long maxBytes,
                       long ingestBatchMaxBytes) {
            this.memory = store == Store.MEMORY ? new MemoryObjectStore() : null;
            this.failing = store == Store.FAILING ? new FailingObjectStore() : null;
            ObjectStore chosen = switch (store) {
                case MEMORY -> memory;
                case FAILING -> failing;
                case NONE -> null;
            };
            var d = PayloadConfig.defaults();
            var config = new PayloadConfig(store == Store.NONE ? "" : "memory", offloadMinBytes, inlineMaxBytes, maxBytes,
                    d.codec(), 0, tableWrites, ingestBatchMaxBytes);
            this.service = PayloadService.withStore(config, chosen, Payloads.CLOCK, io.flowcatalyst.sdk.tsid.Tsid::generate);
        }

        public PayloadService service() {
            return service;
        }

        /// Segment writes the store was asked for (written or refused).
        public int puts() {
            if (memory != null) return memory.puts.get();
            return failing == null ? 0 : failing.puts.get();
        }

        /// Range reads the store was asked for.
        public int reads() {
            if (memory != null) return memory.gets.get();
            return failing == null ? 0 : failing.gets.get();
        }

        /// The keys of the segments the in-memory store holds; empty for any other store.
        public List<String> keys() {
            return memory == null ? List.of() : memory.keys();
        }
    }

    public static Writes writes(boolean tableWrites, Store store, long offloadMinBytes, long inlineMaxBytes,
                                long maxBytes) {
        return new Writes(tableWrites, store, offloadMinBytes, inlineMaxBytes, maxBytes,
                PayloadConfig.DEFAULT_INGEST_BATCH_MAX_BYTES);
    }

    /// [#writes] with the default limits and the batch routes' request cap given
    /// (`FC_INGEST_BATCH_MAX_BYTES`).
    public static Writes writes(boolean tableWrites, Store store, long ingestBatchMaxBytes) {
        var d = PayloadConfig.defaults();
        return new Writes(tableWrites, store, d.offloadMinBytes(), d.inlineMaxBytes(), d.maxBytes(), ingestBatchMaxBytes);
    }

    /// [#writes] with the default limits (offloaded above 5 KiB when there is a store,
    /// 1 MiB in the database, 5 MB at most).
    public static Writes writes(boolean tableWrites, Store store) {
        var d = PayloadConfig.defaults();
        return writes(tableWrites, store, d.offloadMinBytes(), d.inlineMaxBytes(), d.maxBytes());
    }

    /// The payload row `service` prepares for `payload` under the owner's `createdAt` (it
    /// writes the store when the payload is offloaded). Fails the test when refused.
    public static PayloadRow prepare(PayloadService service, String clientId, Instant createdAt, String payload) {
        var item = new PayloadItem(clientId, createdAt, payload.getBytes(StandardCharsets.UTF_8));
        return Payloads.ok(service.prepare(List.of(item)).getFirst());
    }

    /// Inserts `row` into `msg_payloads`, as the writer of its owner would.
    public static void insert(DSLContext db, PayloadRow row) {
        db.insertInto(MSG_PAYLOADS)
                .set(MSG_PAYLOADS.ID, row.id())
                .set(MSG_PAYLOADS.CREATED_AT, row.createdAt().atOffset(ZoneOffset.UTC))
                .set(MSG_PAYLOADS.DATA, row.dataColumn())
                .set(MSG_PAYLOADS.REF, row.refColumn())
                .set(MSG_PAYLOADS.SIZE, row.size())
                .execute();
    }

    /// JSON text of at least `bytes` bytes that JSONB would have changed: keys out of order,
    /// a repeated key, spacing. `seed` varies the content.
    public static String oddJson(int bytes, String seed) {
        String head = "{\"z\": 1,\"a\":  [3, 1] , \"seed\":\"" + seed + "\",\"pad\":\"";
        String tail = "\" , \"z\":2}";
        int pad = Math.max(0, bytes - head.length() - tail.length());
        return head + "x".repeat(pad) + tail;
    }
}
