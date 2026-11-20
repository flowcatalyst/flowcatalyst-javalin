package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The file store's clean-up (Go hand-off section 10, Go `TestFileStore_RemoveExpired`,
/// `TestOpenExpirer`): the date directories before the cutoff go, the cutoff's own date and
/// later stay, a client directory left empty goes, and nothing outside the layout is
/// touched.
class FileObjectStoreExpiryTest {

    private static final LocalDate CUTOFF = LocalDate.parse("2026-08-15");

    @TempDir
    Path dir;

    private void put(FileObjectStore s, String key) throws Exception {
        s.put(key, "x".getBytes(StandardCharsets.UTF_8));
    }

    private void file(String rel) throws Exception {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "keep");
    }

    private boolean exists(String rel) {
        return Files.exists(dir.resolve(rel), LinkOption.NOFOLLOW_LINKS);
    }

    @Test
    void removesTheExpiredDateDirectoriesAndNothingOutsideTheLayout() throws Exception {
        var s = new FileObjectStore(dir);
        put(s, "v1/clt_A/2026-07-01/seg1");
        put(s, "v1/clt_A/2026-07-01/seg2");
        put(s, "v1/clt_A/2026-08-14/seg3"); // the day before the cutoff
        put(s, "v1/clt_A/2026-08-15/seg4"); // the cutoff's own date: kept
        put(s, "v1/_/2026-01-31/seg5");     // the only directory of "_": both go
        put(s, "v1/clt_B/2026-09-01/seg6"); // after the cutoff
        // Outside the layout: kept whatever their dates.
        file("v1/clt_A/2026-7-1/seg");      // not yyyy-mm-dd
        file("v1/clt_A/2026-02-30/seg");    // not a date
        file("v1/clt_A/2026-01-01");        // a file, not a directory
        file("v1/clt.C/2026-01-01/seg");    // not a client segment
        file("v1/a-very-long-client-id-that-is-longer-than-sixty-four-characters-0001/2026-01-01/seg");
        file("v2/clt_A/2026-01-01/seg");    // another version
        file("other/clt_A/2026-01-01/seg"); // outside v1
        file("v1/stray-file");              // a file under v1
        file("v1/clt_D/2026-01-01.bak/seg"); // a date with a suffix
        // A symbolic link named as a client, pointing at a client-shaped tree elsewhere whose
        // date directory is expired: never followed.
        Files.createSymbolicLink(dir.resolve("v1/clt_E"), dir.resolve("other/clt_A"));
        // A symbolic link named as a date, pointing outside: never followed.
        Files.createDirectories(dir.resolve("v1/clt_F"));
        Files.createSymbolicLink(dir.resolve("v1/clt_F/2026-01-01"), dir.resolve("other/clt_A"));
        // A link inside an expired date directory: removed as a link, its target kept.
        Files.createSymbolicLink(dir.resolve("v1/clt_A/2026-07-01/link"), dir.resolve("other"));

        var removal = s.removeExpired(CUTOFF);

        assertThat(removal.failures()).isEmpty();
        assertThat(removal.dateDirectories()).as("2026-07-01 and 2026-08-14 of clt_A, 2026-01-31 of _").isEqualTo(3);
        for (String gone : List.of("v1/clt_A/2026-07-01", "v1/clt_A/2026-08-14", "v1/_/2026-01-31", "v1/_")) {
            assertThat(exists(gone)).as(gone).isFalse();
        }
        for (String kept : List.of("v1/clt_A/2026-08-15/seg4", "v1/clt_B/2026-09-01/seg6",
                "v1/clt_A/2026-7-1/seg", "v1/clt_A/2026-02-30/seg", "v1/clt_A/2026-01-01",
                "v1/clt.C/2026-01-01/seg",
                "v1/a-very-long-client-id-that-is-longer-than-sixty-four-characters-0001/2026-01-01/seg",
                "v2/clt_A/2026-01-01/seg", "other/clt_A/2026-01-01/seg", "v1/stray-file",
                "v1/clt_D/2026-01-01.bak/seg", "v1/clt_E", "v1/clt_F/2026-01-01")) {
            assertThat(exists(kept)).as(kept).isTrue();
        }
        assertThat(Files.isSymbolicLink(dir.resolve("v1/clt_F/2026-01-01"))).isTrue();

        // Nothing left to remove: a second pass removes nothing.
        var again = s.removeExpired(CUTOFF);
        assertThat(again.dateDirectories()).isZero();
        assertThat(again.failures()).isEmpty();
    }

    @Test
    void aStoreNothingWasWrittenToRemovesNothing() {
        var s = new FileObjectStore(dir.resolve("never"));
        var removal = s.removeExpired(CUTOFF);
        assertThat(removal.dateDirectories()).isZero();
        assertThat(removal.failures()).isEmpty();
    }

    /// A directory that cannot be removed is reported and the others are still removed.
    @Test
    void aDirectoryThatCannotBeRemovedIsReportedAndTheRestStillGo() throws Exception {
        var s = new FileObjectStore(dir);
        put(s, "v1/clt_A/2026-07-01/seg1");
        put(s, "v1/clt_B/2026-07-01/seg2");
        Path locked = dir.resolve("v1/clt_A");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var removal = s.removeExpired(CUTOFF);
            assertThat(removal.failures()).as("clt_A's date directory could not be removed").isNotEmpty();
            assertThat(removal.dateDirectories()).isEqualTo(1);
            assertThat(exists("v1/clt_A/2026-07-01")).isTrue();
            assertThat(exists("v1/clt_B")).as("the other client's expired directory, then the client, are gone").isFalse();
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void dateNamesAreExactlyARealDate() {
        assertThat(FileObjectStore.dateOf("2026-08-15")).contains(LocalDate.parse("2026-08-15"));
        assertThat(FileObjectStore.dateOf("2026-02-30")).isEmpty();
        assertThat(FileObjectStore.dateOf("2026-8-15")).isEmpty();
        assertThat(FileObjectStore.dateOf("+2026-08-15")).isEmpty();
        assertThat(FileObjectStore.dateOf("+10000-01-01")).as("a date ISO parsing accepts, not yyyy-mm-dd").isEmpty();
        assertThat(FileObjectStore.dateOf("2026-08-15 ")).isEmpty();
        assertThat(FileObjectStore.dateOf("２０２６-08-15")).as("ASCII digits only").isEmpty();
    }

    /// Only a file store is cleaned by the platform; S3's bucket rule expires it.
    @Test
    void onlyAFileStoreHasAnExpirer() {
        assertThat(PayloadExpirer.forStore("")).isEmpty();
        assertThat(PayloadExpirer.forStore(null)).isEmpty();
        assertThat(PayloadExpirer.forStore("s3://bucket/prefix")).as("S3 is never cleaned by the platform").isEmpty();
        assertThat(PayloadExpirer.forStore("file://" + dir)).get().isInstanceOf(FileObjectStore.class);
        assertThatThrownBy(() -> PayloadExpirer.forStore("file://relative")).isInstanceOf(IllegalStateException.class);
        assertThat(PayloadExpirer.class.isAssignableFrom(S3ObjectStore.class)).isFalse();
    }
}
