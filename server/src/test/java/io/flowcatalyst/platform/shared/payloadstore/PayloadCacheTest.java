package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/// [PayloadCache] (Go hand-off section 4.5): bounded by the sum of payload lengths, least
/// recently used out, nothing over an eighth of the bound, its own copies, safe under
/// concurrent virtual threads.
class PayloadCacheTest {

    private static byte[] bytes(int n, char c) {
        byte[] b = new byte[n];
        Arrays.fill(b, (byte) c);
        return b;
    }

    @Test
    void disabledAtZero() {
        var c = new PayloadCache(0);
        c.put("a", "x".getBytes(StandardCharsets.UTF_8));
        assertThat(c.get("a")).isEmpty();
        assertThat(c.size()).isZero();
    }

    @Test
    void byteBoundAndLeastRecentlyUsedOut() {
        var c = new PayloadCache(800); // entries up to 100 bytes
        for (int i = 0; i < 8; i++) {
            c.put("p" + i, bytes(100, 'a'));
        }
        assertThat(c.usedBytes()).isEqualTo(800);
        assertThat(c.size()).isEqualTo(8);

        assertThat(c.get("p0")).as("p0 is now the most recently used; p1 the least").isPresent();
        c.put("p8", bytes(100, 'b'));
        assertThat(c.usedBytes()).isEqualTo(800);
        assertThat(c.size()).isEqualTo(8);
        assertThat(c.get("p1")).as("the least recently used went").isEmpty();
        assertThat(c.get("p0")).isPresent();
        assertThat(c.get("p8")).isPresent();

        // A smaller entry evicts only as much as it needs: one 100-byte entry.
        c.put("small", bytes(5, 'c'));
        assertThat(c.usedBytes()).isEqualTo(705);
        assertThat(c.size()).isEqualTo(8);
    }

    @Test
    void anEighthExactlyIsCachedAndOneByteMoreIsNot() {
        var c = new PayloadCache(800);
        c.put("exact", bytes(100, 'a'));
        c.put("over", bytes(101, 'a'));
        assertThat(c.get("exact")).as("an eighth exactly is cached").isPresent();
        assertThat(c.get("over")).as("one byte more is not").isEmpty();
        assertThat(c.usedBytes()).isEqualTo(100);
    }

    @Test
    void keepsItsOwnCopies() {
        var c = new PayloadCache(1 << 10);
        byte[] in = "payload".getBytes(StandardCharsets.UTF_8);
        c.put("p", in);
        in[0] = 'X';
        byte[] out = c.get("p").orElseThrow();
        assertThat(new String(out, StandardCharsets.UTF_8)).isEqualTo("payload");
        out[0] = 'Y';
        assertThat(new String(c.get("p").orElseThrow(), StandardCharsets.UTF_8)).isEqualTo("payload");
    }

    @Test
    void concurrentUseKeepsTheBound() throws InterruptedException {
        var c = new PayloadCache(16 << 10);
        var wrongLength = new AtomicInteger();
        var threads = new ArrayList<Thread>();
        for (int g = 0; g < 16; g++) {
            int gg = g;
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 500; i++) {
                    int k = (gg * 31 + i) % 97;
                    byte[] want = bytes(100 + k, (char) ('a' + k % 26));
                    c.put("p" + k, want);
                    c.get("p" + k).ifPresent(got -> {
                        if (got.length != want.length) {
                            wrongLength.incrementAndGet();
                        }
                    });
                }
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        assertThat(wrongLength).hasValue(0);
        assertThat(c.usedBytes()).isLessThanOrEqualTo(16 << 10).isPositive();
    }
}
