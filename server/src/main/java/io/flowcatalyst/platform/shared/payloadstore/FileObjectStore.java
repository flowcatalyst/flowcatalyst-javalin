package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.platform.shared.Failures;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/// Objects as files under a directory (`FC_PAYLOAD_STORE=file:///abs/path`): for fcdev,
/// tests and a single node, or several sharing the directory. The key's `/` maps to the
/// platform's separator; the key grammar keeps every path inside the directory.
///
/// The directory is made by the start-up check ([#startupCheck]) and by every write, not by
/// the constructor: a root that cannot be made is reported `DEGRADED` and fails a write
/// (which falls back to the database), never the server's start.
///
/// The platform cleans this store itself ([#removeExpired], the partition manager's daily
/// pass), so the process that runs the partition manager must see the directory the
/// writers use.
public final class FileObjectStore implements ObjectStore, PayloadExpirer {

    private final Path dir;

    public FileObjectStore(Path dir) {
        Objects.requireNonNull(dir, "dir");
        if (!dir.isAbsolute()) {
            throw new IllegalArgumentException("file payload store directory must be absolute: " + dir);
        }
        this.dir = dir.normalize();
    }

    private Path path(String key) {
        ObjectStore.requireKey(key);
        return dir.resolve(key.replace('/', dir.getFileSystem().getSeparator().charAt(0)));
    }

    /// Writes `data` to a temporary file beside the final path, forces it to disk and
    /// renames it into place, so a reader sees the whole object or none.
    @Override
    public void put(String key, byte[] data) throws IOException {
        Path target = path(key);
        Path parent = target.getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".segment-", "");
        boolean moved = false;
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("file payload store: the file system cannot rename " + tmp + " into place atomically", e);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    @Override
    public Range getRange(String key, long offset, long length) throws IOException {
        Path p = path(key);
        ObjectStore.requireRange(key, offset, length);
        try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
            long size = ch.size();
            if (offset >= size) {
                return new Range.Bytes(new byte[0]);
            }
            int want = (int) Math.min(Math.min(length, size - offset), Integer.MAX_VALUE - 8);
            ByteBuffer buf = ByteBuffer.allocate(want);
            long pos = offset;
            while (buf.hasRemaining()) {
                int n = ch.read(buf, pos);
                if (n < 0) {
                    break;
                }
                pos += n;
            }
            byte[] out = new byte[buf.position()];
            buf.flip().get(out);
            return new Range.Bytes(out);
        } catch (NoSuchFileException e) {
            return new Range.NotFound(key);
        }
    }

    @Override
    public StoreKind kind() {
        return StoreKind.FILE;
    }

    @Override
    public String location() {
        return dir.toString();
    }

    /// Makes the directory, then writes and removes a temporary file in it: a store that
    /// passes has been written to.
    @Override
    public StartupCheck startupCheck() {
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, ".health-", "");
            Files.delete(probe);
            return new StartupCheck.Proven();
        } catch (IOException | UncheckedIOException | SecurityException e) {
            return new StartupCheck.Failed("cannot write in " + dir + ": " + Failures.describe(e));
        }
    }

    /// Removes the date directories `v1/<client>/<yyyy-mm-dd>` whose date is before
    /// `cutoff`, then each client directory left empty. It touches nothing else: an entry
    /// under `v1` that is not a directory named as [PayloadKeys#clientSegment] names one, a
    /// date directory not named exactly `yyyy-mm-dd` (a real date), a symbolic link (never
    /// followed, here or inside a removed directory), another version, anything outside
    /// `v1`. A directory that cannot be removed is reported in [Removal#failures] and the
    /// others are still removed.
    @Override
    public Removal removeExpired(LocalDate cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        Path root = dir.resolve(PayloadKeys.VERSION);
        List<Path> clients;
        try {
            clients = entries(root);
        } catch (NoSuchFileException _) {
            return new Removal(0, List.of()); // nothing written yet
        } catch (IOException e) {
            return new Removal(0, List.of(e));
        }
        int removed = 0;
        var failures = new ArrayList<IOException>();
        for (Path client : clients) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            String name = client.getFileName().toString();
            if (!Files.isDirectory(client, LinkOption.NOFOLLOW_LINKS) || !PayloadKeys.clientSegment(name).equals(name)) {
                continue;
            }
            List<Path> dates;
            try {
                dates = entries(client);
            } catch (IOException e) {
                failures.add(e);
                continue;
            }
            int left = dates.size();
            for (Path date : dates) {
                if (!Files.isDirectory(date, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                var day = dateOf(date.getFileName().toString());
                if (day.isEmpty() || !day.get().isBefore(cutoff)) {
                    continue;
                }
                try {
                    deleteTree(date);
                    removed++;
                    left--;
                } catch (IOException e) {
                    failures.add(e);
                }
            }
            if (left == 0) {
                // Refused when the directory gained an entry since it was read: kept.
                try {
                    Files.delete(client);
                } catch (NoSuchFileException _) {
                    // removed by another pass
                } catch (IOException e) {
                    failures.add(e);
                }
            }
        }
        return new Removal(removed, failures);
    }

    private static final Pattern DATE_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    /// The date a directory is named for, when it is named exactly `yyyy-mm-dd` and that is
    /// a real date (`2026-02-30` is not).
    static Optional<LocalDate> dateOf(String name) {
        if (!DATE_NAME.matcher(name).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDate.parse(name, DateTimeFormatter.ISO_LOCAL_DATE));
        } catch (DateTimeParseException _) {
            return Optional.empty();
        }
    }

    private static List<Path> entries(Path directory) throws IOException {
        var out = new ArrayList<Path>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            stream.forEach(out::add);
        }
        return out;
    }

    /// Removes `top` and everything under it, removing a symbolic link inside it as a link,
    /// never what it points at.
    private static void deleteTree(Path top) throws IOException {
        Files.walkFileTree(top, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
