package io.flowcatalyst.platform.shared.payloadstore;

import org.jooq.DSLContext;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;

/// The payload store's fixtures for the readers' tests in other packages (events,
/// dispatch jobs, delivery): a service over an in-memory store that counts its reads, one
/// over a store that fails every call, and the `msg_payloads` rows a writer would have
/// inserted. No writer exists yet in this port (slice 3), so a reader's test prepares the
/// payload row here and inserts the event or job row pointing at it itself.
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
