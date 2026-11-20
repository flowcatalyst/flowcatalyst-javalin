package io.flowcatalyst.platform.shared.payloadstore;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/// A payload store whose expired payloads the platform removes itself (Go hand-off
/// section 10). Only [FileObjectStore] implements it. The S3 store is never cleaned by the
/// platform, whose role there has no delete permission: its objects expire by a lifecycle
/// rule on the bucket's prefix, which the infrastructure sets (the partition retention plus
/// 35 days).
///
/// The partition manager's daily pass calls it ([io.flowcatalyst.stream.PartitionManager]).
public interface PayloadExpirer {

    /// How long a stored payload outlives the retention of `msg_payloads`: a monthly
    /// partition keeps a row up to 31 days past the retention. The S3 lifecycle rule's
    /// figure too (125 days at the default 90-day retention).
    int SLACK_DAYS = 35;

    /// Removes the payloads written on a UTC date before `cutoff` (the cutoff's own date
    /// is kept), and nothing that is not in the layout the store writes. Blocks on the file
    /// system; stops early when the thread is interrupted.
    Removal removeExpired(LocalDate cutoff);

    /// What [#removeExpired] did: the date directories it removed, and the failures of the
    /// ones it could not remove (the others are still removed).
    record Removal(int dateDirectories, List<IOException> failures) {
        public Removal {
            failures = List.copyOf(Objects.requireNonNull(failures, "failures"));
        }
    }

    /// The expirer of the store `url` names (`FC_PAYLOAD_STORE`) when the platform cleans
    /// that kind of store: a `file://` store. Empty for no store and for an S3 store, and
    /// no S3 client is built. A malformed `file://` value throws [IllegalStateException]
    /// (the platform's start refuses it too).
    static Optional<PayloadExpirer> forStore(String url) {
        String value = url == null ? "" : url.strip();
        if (!value.startsWith(ObjectStores.FILE_SCHEME)) {
            return Optional.empty();
        }
        return ObjectStores.open(value).filter(PayloadExpirer.class::isInstance).map(PayloadExpirer.class::cast);
    }
}
