package io.flowcatalyst.platform.shared.payloadstore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/// Objects as files under a directory (`FC_PAYLOAD_STORE=file:///abs/path`): for fcdev,
/// tests and a single node, or several sharing the directory. The key's `/` maps to the
/// platform's separator; the key grammar keeps every path inside the directory.
///
/// The directory is made by the first write, not here: a root that cannot be made fails
/// a write (which falls back to the database), never the server's start.
public final class FileObjectStore implements ObjectStore {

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
}
