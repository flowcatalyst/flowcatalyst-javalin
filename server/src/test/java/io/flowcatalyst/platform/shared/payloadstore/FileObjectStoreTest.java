package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [FileObjectStore]: objects at the key's path, written whole (temporary file, forced,
/// renamed), range reads clipped at the end, a distinct not-found, and no key that leaves
/// the directory.
class FileObjectStoreTest {

    @TempDir
    Path dir;

    private static byte[] bytes(ObjectStore.Range r) {
        return ((ObjectStore.Range.Bytes) r).bytes();
    }

    @Test
    void putAndRangeRead() throws Exception {
        var s = new FileObjectStore(dir);
        String key = "v1/clt_A/2026-11-20/0ABCDEFGHJKMN";
        byte[] obj = "0123456789abcdefghij".getBytes(StandardCharsets.UTF_8);
        s.put(key, obj);

        assertThat(Files.readAllBytes(dir.resolve("v1").resolve("clt_A").resolve("2026-11-20").resolve("0ABCDEFGHJKMN")))
                .as("stored under the key's path").isEqualTo(obj);
        try (var entries = Files.list(dir.resolve("v1/clt_A/2026-11-20"))) {
            assertThat(entries.toList()).as("no temporary file left behind").hasSize(1);
        }

        assertThat(new String(bytes(s.getRange(key, 10, 5)), StandardCharsets.UTF_8)).isEqualTo("abcde");
        assertThat(new String(bytes(s.getRange(key, 15, 100)), StandardCharsets.UTF_8)).as("clipped at the end").isEqualTo("fghij");
        assertThat(bytes(s.getRange(key, 20, 5))).as("past the end").isEmpty();
        assertThat(s.getRange("v1/clt_A/2026-11-20/NOPE", 0, 5)).isInstanceOf(ObjectStore.Range.NotFound.class);
        assertThat(s.getRange("v1/clt_Z/2026-11-20/NOPE", 0, 5)).as("no directory either").isInstanceOf(ObjectStore.Range.NotFound.class);

        // A second write of the key replaces the object whole.
        s.put(key, "new".getBytes(StandardCharsets.UTF_8));
        assertThat(bytes(s.getRange(key, 0, 100))).isEqualTo("new".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aKeyThatWouldLeaveTheDirectoryIsRefused() {
        var s = new FileObjectStore(dir);
        assertThatThrownBy(() -> s.put("v1/../../escape", new byte[] {1})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.getRange("../escape", 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.getRange("/abs", 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(dir.getParent().resolve("escape")).doesNotExist();
    }

    @Test
    void anEmptyRangeIsRefused() {
        var s = new FileObjectStore(dir);
        assertThatThrownBy(() -> s.getRange("v1/_/2026-11-20/K", 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.getRange("v1/_/2026-11-20/K", -1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    /// A root that cannot be made fails the write (which falls back to the database), not
    /// the construction.
    @Test
    void aRootThatCannotBeMadeFailsTheWrite() throws Exception {
        Path blocker = Files.writeString(dir.resolve("blocker"), "a file, not a directory");
        var s = new FileObjectStore(blocker.resolve("payloads"));
        assertThatThrownBy(() -> s.put("v1/_/2026-11-20/K", new byte[] {1})).isInstanceOf(java.io.IOException.class);
    }

    @Test
    void openNamesTheKinds() throws Exception {
        var file = ObjectStores.open("file://" + dir).orElseThrow();
        assertThat(file.kind()).isEqualTo(StoreKind.FILE);
        assertThat(file.location()).isEqualTo(dir.toString());
        assertThat(ObjectStores.open("")).isEmpty();
        assertThat(ObjectStores.open("   ")).isEmpty();
    }
}
