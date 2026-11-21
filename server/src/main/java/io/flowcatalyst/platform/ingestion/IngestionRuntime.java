package io.flowcatalyst.platform.ingestion;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/// The rules of the runtime contract that need no database
/// (`docs/spec/ingestion.md` §12; Go `runtime.go`, `report.go`, `lease.go`,
/// `release.go`, `failures.go`'s `StripNUL` and `runtimeapi/api.go`'s
/// `knownBuiltins`), held to Go's own answers by
/// `IngestionRuntimeGoVectorsTest`.
public final class IngestionRuntime {

    /// The contract version the platform speaks (design section 7). It serves
    /// this one and the one before it; additive changes do not bump it.
    public static final int CONTRACT_VERSION = 2;
    /// The oldest contract version served.
    public static final int MIN_CONTRACT_VERSION = CONTRACT_VERSION - 1;

    /// How long a lease lasts without being renewed (`FC_INGESTION_LEASE_SECONDS`);
    /// a runtime renews it by polling, every minute.
    public static final Duration DEFAULT_LEASE = Duration.ofMinutes(3);
    /// The shortest lease the platform starts with: a runtime polls every
    /// minute and stops a single-owner route before its lease would end, so a
    /// shorter lease leaves no room for one missed or slow poll.
    public static final Duration MIN_LEASE = Duration.ofMinutes(2);
    /// How long a FAILED or FAILING route state keeps an ingestion away from
    /// the runtime that reported it, while another live runtime has not failed
    /// it (`FC_INGESTION_UNHEALTHY_COOLDOWN`).
    public static final Duration DEFAULT_UNHEALTHY_COOLDOWN = Duration.ofMinutes(10);
    /// How far back a runtime returning after a gap looks for the fleet it is
    /// part of (`FC_INGESTION_RECENT_WINDOW`).
    public static final Duration DEFAULT_RECENT_WINDOW = Duration.ofMinutes(10);
    /// How far ahead of the platform's clock a time a runtime sends may be
    /// before it is recorded as now.
    public static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    /// The longest value a polled source keeps, in characters.
    public static final int MAX_STATE_VALUE = 4000;
    /// The most ingestions one release names.
    public static final int MAX_RELEASE_IDS = 1000;
    /// The longest step of a test answer, in characters.
    public static final int MAX_STEP_LENGTH = 500;
    /// The longest window a report may carry.
    public static final Duration MAX_WINDOW = Duration.ofHours(24);

    private IngestionRuntime() {
    }

    /// Whether the platform serves contract version `v`.
    public static boolean supportedContract(long v) {
        return v >= MIN_CONTRACT_VERSION && v <= CONTRACT_VERSION;
    }

    /// The words of the 426 for a contract version not served.
    public static String unsupportedContractMessage(long got) {
        return "contract version " + got + " is not supported; the platform serves " + MIN_CONTRACT_VERSION + " to "
                + CONTRACT_VERSION;
    }

    /// How many of `polled` polled ingestions of a kind one of the `runtimes`
    /// live runtimes that carry the kind may hold: an even split, rounded up
    /// so that none is left without a holder. No runtime counts as one.
    public static int fairShare(int polled, int runtimes) {
        int r = Math.max(runtimes, 1);
        return (polled + r - 1) / r;
    }

    /// Whether a runtime that last polled at `lastSeen` and said goodbye at
    /// `left` (`null`: never) is live at `now`: it polled within one lease and
    /// has not left since that poll.
    public static boolean liveAt(Instant lastSeen, Instant left, Instant now, Duration lease) {
        return lastSeen.isAfter(now.minus(lease)) && (left == null || left.isBefore(lastSeen));
    }

    /// `t`, or `now` when `t` is more than [#CLOCK_SKEW] ahead of it: a runtime
    /// with a wrong clock cannot write rows from the future that read as the
    /// newest for weeks.
    public static Instant clampFuture(Instant t, Instant now) {
        return t.isAfter(now.plus(CLOCK_SKEW)) ? now : t;
    }

    /// `s` without its NUL characters (Go `StripNUL`): Postgres refuses them in
    /// text and in JSONB, and one would make a whole report fail. `null` stays
    /// `null`.
    public static String stripNul(String s) {
        if (s == null || s.indexOf('\0') < 0) return s;
        return s.replace("\0", "");
    }

    /// The built-in kinds this platform knows from a poll's `builtinKinds`: a
    /// name it does not know (a newer runtime's kind) runs nothing here, so it
    /// is not stored. `null` (not declared) stays `null`; a declared list stays
    /// a list, empty when nothing in it is known.
    public static List<String> knownBuiltins(List<String> declared) {
        if (declared == null) return null;
        List<String> out = new ArrayList<>();
        for (String k : declared) {
            if (!BuiltInKind.CUSTOM.wire().equals(k) && BuiltInKind.isBuiltIn(k) && !out.contains(k)) out.add(k);
        }
        return List.copyOf(out);
    }

    /// The lease as the poll's answer writes it (`leaseFor`, ISO 8601: `PT3M`).
    public static String leaseFor(Duration lease) {
        return new IsoDuration(lease.toNanos()).toString();
    }

    /// Go's order of strings (`cmp.Compare`, the byte order of UTF-8): code point
    /// order, which differs from [String#compareTo] where a surrogate pair meets
    /// a character from U+E000 to U+FFFF.
    public static int compareCodePoints(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) return Integer.compare(x, y);
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Boolean.compare(i < a.length(), j < b.length());
    }
}
