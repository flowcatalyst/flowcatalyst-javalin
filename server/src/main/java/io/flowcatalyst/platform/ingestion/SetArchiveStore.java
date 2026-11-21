package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.function.Digest;
import io.flowcatalyst.platform.function.artifact.ArtifactBlobStore;
import io.flowcatalyst.platform.function.artifact.ArtifactException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/// Where a set keeps what each apply was given (`docs/spec/ingestion.md`
/// §10.4; Go's `SetArchive artifact.Store`): content-addressed by the sha256
/// of the archive, so an archive left behind by a transaction that rolled back
/// is garbage, never a wrong answer.
public interface SetArchiveStore {

    /// The store could not be reached, or there is none.
    final class Unavailable extends RuntimeException {
        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /// Keeps `data` under `digest` (idempotent).
    void put(String digest, byte[] data);

    /// The archive kept under `digest`; empty when the store no longer holds it.
    Optional<byte[]> open(String digest);

    boolean exists(String digest);

    /// Forgets the archive; not an error when it is not there.
    void delete(String digest);

    /// The archives in the platform's artifact store (`FC_FN_ARTIFACT_STORE`),
    /// beside the function artifacts and apart from them: under the store's
    /// own name [#NAMESPACE], which no function id can take (function ids are
    /// `fnc_…`).
    static SetArchiveStore over(ArtifactBlobStore blobs) {
        return new Blobs(Objects.requireNonNull(blobs, "blobs"));
    }

    /// No artifact store is configured: an apply that would record itself, and
    /// every read of an archive, is refused (Go always has a store; its default
    /// is a local directory).
    static SetArchiveStore none() {
        return new None();
    }

    String NAMESPACE = "ingestion_set_archives";

    record Blobs(ArtifactBlobStore blobs) implements SetArchiveStore {
        @Override
        public void put(String digest, byte[] data) {
            Path tmp = null;
            try {
                tmp = Files.createTempFile("ingestion-set-archive-", ".json");
                Files.write(tmp, data);
                blobs.put(NAMESPACE, digest(digest), tmp);
            } catch (IOException | ArtifactException e) {
                throw new Unavailable("the set archive could not be written: " + e.getMessage(), e);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                        // a temporary file left behind is the operating system's to clear
                    }
                }
            }
        }

        @Override
        public Optional<byte[]> open(String digest) {
            try (InputStream in = blobs.open(NAMESPACE, digest(digest))) {
                return Optional.of(in.readAllBytes());
            } catch (ArtifactException e) {
                if (e.reason() instanceof ArtifactException.NotFound) return Optional.empty();
                throw new Unavailable("the set archive could not be read: " + e.getMessage(), e);
            } catch (IOException e) {
                throw new Unavailable("the set archive could not be read: " + e.getMessage(), e);
            }
        }

        @Override
        public boolean exists(String digest) {
            try {
                return blobs.exists(NAMESPACE, digest(digest));
            } catch (ArtifactException e) {
                throw new Unavailable("the set archive could not be read: " + e.getMessage(), e);
            }
        }

        @Override
        public void delete(String digest) {
            try {
                blobs.delete(NAMESPACE, digest(digest));
            } catch (ArtifactException e) {
                throw new Unavailable("the set archive could not be removed: " + e.getMessage(), e);
            }
        }

        private static Digest digest(String hex) {
            return new Digest("sha256:" + hex);
        }
    }

    record None() implements SetArchiveStore {
        private static Unavailable none() {
            return new Unavailable("no artifact store is configured (FC_FN_ARTIFACT_STORE)", null);
        }

        @Override
        public void put(String digest, byte[] data) {
            throw none();
        }

        @Override
        public Optional<byte[]> open(String digest) {
            throw none();
        }

        @Override
        public boolean exists(String digest) {
            throw none();
        }

        @Override
        public void delete(String digest) {
            throw none();
        }
    }
}
