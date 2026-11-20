package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static org.assertj.core.api.Assertions.assertThat;

/// The golden vectors: the storage contract between implementations that share one
/// database and one payload store (Go hand-off section 4, "Golden vectors").
///
/// `payloadstore/payload_vectors.json` is the Go platform's
/// `internal/platform/shared/payloadstore/testdata/payload_vectors.json`, copied unchanged:
/// two segments Go wrote (one per codec) and, for each payload in them, its reference, its
/// size and the payload. This port must resolve every reference of it.
///
/// The other direction: [#writeThisPortsVectors()] writes a file of the same shape with
/// this port's own encoder (`target/payload_vectors_java.json` of the server module), for
/// the Go reader to resolve.
class PayloadVectorsTest {

    static final Path JAVA_VECTORS = Path.of("target", "payload_vectors_java.json");

    @Test
    void resolvesEveryGoReference() throws Exception {
        JsonNode segments;
        try (InputStream in = getClass().getResourceAsStream("/payloadstore/payload_vectors.json")) {
            assertThat(in).as("the Go vectors on the test classpath").isNotNull();
            segments = Json.MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertThat(segments.size()).isEqualTo(2);
        var codecs = new ArrayList<String>();
        int resolved = 0;
        for (JsonNode seg : segments) {
            codecs.add(seg.get("codec").asString());
            resolved += resolveAll(seg);
        }
        assertThat(codecs).containsExactlyInAnyOrder("zstd", "none");
        assertThat(resolved).isEqualTo(2 * payloads().size());
    }

    /// Resolves every payload of one segment as a reader does: parse the reference, take
    /// its range of the segment, check the CRC-32C, decode bounded by the size, compare;
    /// and through the service, over a store holding the segment under its key.
    private static int resolveAll(JsonNode seg) throws Exception {
        byte[] segment = HexFormat.of().parseHex(seg.get("segmentHex").asString());
        String key = seg.get("key").asString();
        var store = new MemoryObjectStore();
        store.put(key, segment);
        var service = Payloads.service(Payloads.withCache(PayloadConfig.defaults(), 0), store);
        assertThat(seg.get("payloads").size()).isEqualTo(payloads().size());
        int n = 0;
        for (JsonNode p : seg.get("payloads")) {
            String name = seg.get("codec").asString() + "/" + p.get("name").asString();
            String storedRef = p.get("ref").asString();
            int size = p.get("size").asInt();
            byte[] want = p.get("payload").asString().getBytes(StandardCharsets.UTF_8);

            PayloadRef ref = ok(PayloadRef.parse(storedRef));
            assertThat(ref.stored()).as("%s: a reference re-formats to the same string", name).isEqualTo(storedRef);
            assertThat(ref.key()).isEqualTo(key);
            assertThat(ref.codec().wireName()).isEqualTo(seg.get("codec").asString());
            assertThat(ref.offset() + ref.length()).isLessThanOrEqualTo(segment.length);
            byte[] part = Arrays.copyOfRange(segment, (int) ref.offset(), (int) (ref.offset() + ref.length()));
            assertThat(PayloadService.crc32c(part)).as("%s: CRC-32C of the stored bytes", name).isEqualTo(ref.crc32c());
            assertThat(ok(ref.codec().decode(part, size))).as(name).isEqualTo(want);
            assertThat(size).isEqualTo(want.length);
            // One byte more than the frame holds is refused: the size bounds the decode.
            err(ref.codec().decode(part, size + 1));

            assertThat(ok(service.resolve(new StoredPayload.Offloaded("p" + n, storedRef, size))))
                    .as("%s through the service", name).isEqualTo(want);
            n++;
        }
        return n;
    }

    /// Writes this port's own segments for the same five payloads, both codecs, in the
    /// Go file's shape, then checks they resolve here too. The Go reader is run over the
    /// file outside this suite.
    @Test
    void writeThisPortsVectors() throws Exception {
        var segments = List.of(
                segment(PayloadCodec.ZSTD, "v1/clt_0HZXK3M9P2Q7R/2026-11-20/0HZXK3M9P2Q7S"),
                segment(PayloadCodec.NONE, "v1/_/2026-11-20/0HZXK3M9P2Q7T"));
        String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(segments) + "\n";
        Files.createDirectories(JAVA_VECTORS.getParent());
        Files.writeString(JAVA_VECTORS, json, StandardCharsets.UTF_8);

        JsonNode back = Json.MAPPER.readTree(Files.readString(JAVA_VECTORS));
        int resolved = 0;
        for (JsonNode seg : back) {
            resolved += resolveAll(seg);
        }
        assertThat(resolved).isEqualTo(2 * payloads().size());
    }

    private static Map<String, Object> segment(PayloadCodec codec, String key) {
        var seg = new java.io.ByteArrayOutputStream();
        var items = new ArrayList<Map<String, Object>>();
        for (var p : payloads()) {
            byte[] payload = p.getValue().getBytes(StandardCharsets.UTF_8);
            byte[] stored = codec.encode(payload);
            var ref = new PayloadRef(key, seg.size(), stored.length, codec, PayloadService.crc32c(stored));
            seg.writeBytes(stored);
            var item = new LinkedHashMap<String, Object>();
            item.put("name", p.getKey());
            item.put("ref", ref.stored());
            item.put("size", payload.length);
            item.put("payload", p.getValue());
            items.add(item);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("key", key);
        out.put("codec", codec.wireName());
        out.put("segmentHex", HexFormat.of().formatHex(seg.toByteArray()));
        out.put("payloads", items);
        return out;
    }

    /// The five payloads of the Go vectors, built as Go's `vectorPayloads` builds them.
    static List<Map.Entry<String, String>> payloads() {
        var lines = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            lines.add("{\"sku\":\"SKU-" + "7".repeat(i % 5 + 1)
                    + "\",\"description\":\"Sparkling water 500 ml\",\"quantity\":" + (char) ('1' + i % 9) + ",\"picked\":true}");
        }
        return List.of(
                Map.entry("odd spacing and key order, as a producer sent it", "{\"b\":1,  \"a\":2, \"a\":3}"),
                Map.entry("non-ASCII text", "{\"name\":\"Zoë Nyembezi\",\"note\":\"näive café, 5 €, 日本語\"}"),
                Map.entry("empty object, the data of an event with none", "{}"),
                Map.entry("a repetitive document that compresses well",
                        "{\"orderId\":\"ORD-000000042\",\"lines\":[" + String.join(",", lines) + "]}"),
                Map.entry("not JSON: a job's payload may be any text", "plain text\nwith two lines\tand a tab"));
    }

    /// The payloads this port rebuilds are the Go file's, byte for byte.
    @Test
    void thePayloadsAreGos() throws Exception {
        JsonNode segments;
        try (InputStream in = getClass().getResourceAsStream("/payloadstore/payload_vectors.json")) {
            segments = Json.MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        var goPayloads = new ArrayList<String>();
        segments.get(0).get("payloads").forEach(p -> goPayloads.add(p.get("payload").asString()));
        assertThat(goPayloads).containsExactlyElementsOf(payloads().stream().map(Map.Entry::getValue).toList());
    }
}
