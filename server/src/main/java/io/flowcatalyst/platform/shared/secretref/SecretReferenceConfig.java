package io.flowcatalyst.platform.shared.secretref;

import io.flowcatalyst.server.EnvReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The resolver's settings (`docs/spec/secret-references.md` §2, §4), read
/// once at start-up:
///
/// | Variable | Default | Rule |
/// |---|---|---|
/// | `FC_SECRET_REFERENCE_ALLOW` | empty | comma-separated entries, each trimmed, empty ones dropped; empty: the feature is off |
/// | `FC_SECRET_REFERENCE_TTL` | `5m` | a Go duration (`90s`, `5m`, `1h30m`); unparseable or not positive: WARN and the default |
/// | `FC_SECRET_REFERENCE_MAX_STALE` | `1h` | the same rule |
///
/// Unlike the payload knobs, a bad duration does not stop the server (Go's
/// rule: these tune a cache, they do not decide where data lives).
///
/// @param allow       the allow-list entries; empty turns the feature off
/// @param ttl         how long a resolved value is served without asking AWS again
/// @param maxStale    how long after it was fetched a value is still served while a refresh fails
/// @param negativeTtl how long a failed fetch is remembered before AWS is asked again
public record SecretReferenceConfig(List<String> allow, Duration ttl, Duration maxStale, Duration negativeTtl) {

    private static final Logger LOG = LoggerFactory.getLogger(SecretReferenceConfig.class);

    public static final String ENV_ALLOW = "FC_SECRET_REFERENCE_ALLOW";
    public static final String ENV_TTL = "FC_SECRET_REFERENCE_TTL";
    public static final String ENV_MAX_STALE = "FC_SECRET_REFERENCE_MAX_STALE";

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_MAX_STALE = Duration.ofHours(1);
    /// Not configurable (Go's constant): a 15 s re-render loop does not ask AWS every 15 s.
    public static final Duration DEFAULT_NEGATIVE_TTL = Duration.ofSeconds(30);

    public SecretReferenceConfig {
        allow = List.copyOf(Objects.requireNonNull(allow, "allow"));
        ttl = positiveOr(ttl, DEFAULT_TTL);
        maxStale = positiveOr(maxStale, DEFAULT_MAX_STALE);
        negativeTtl = positiveOr(negativeTtl, DEFAULT_NEGATIVE_TTL);
    }

    /// The feature off: no entry, the default durations.
    public static SecretReferenceConfig disabled() {
        return new SecretReferenceConfig(List.of(), DEFAULT_TTL, DEFAULT_MAX_STALE, DEFAULT_NEGATIVE_TTL);
    }

    /// `allow` with the default durations.
    public static SecretReferenceConfig allowing(String... entries) {
        return new SecretReferenceConfig(List.of(entries), DEFAULT_TTL, DEFAULT_MAX_STALE, DEFAULT_NEGATIVE_TTL);
    }

    /// The configuration the environment gives. Logs one WARN per allow-list
    /// entry that admits more than its author likely meant, and per invalid duration.
    public static SecretReferenceConfig fromEnv(EnvReader env) {
        List<String> allow = splitAllow(env.get(ENV_ALLOW));
        AllowEntries.warnLoose(allow);
        return new SecretReferenceConfig(allow, durationEnv(env, ENV_TTL, DEFAULT_TTL),
                durationEnv(env, ENV_MAX_STALE, DEFAULT_MAX_STALE), DEFAULT_NEGATIVE_TTL);
    }

    static List<String> splitAllow(String v) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String p : v.split(",", -1)) {
            String t = p.strip();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static Duration durationEnv(EnvReader env, String name, Duration def) {
        String v = env.get(name);
        if (v == null || v.isEmpty()) return def;
        Optional<Duration> d = parseGoDuration(v);
        if (d.isEmpty() || d.get().isZero() || d.get().isNegative()) {
            LOG.atWarn().setMessage("secret reference: ignoring an invalid duration")
                    .addKeyValue("name", name).addKeyValue("value", v).addKeyValue("default", def.toString()).log();
            return def;
        }
        return d.get();
    }

    private static final Pattern UNIT = Pattern.compile("([0-9]*(?:\\.[0-9]*)?)(ns|us|µs|μs|ms|s|m|h)");

    /// A Go `time.ParseDuration` string: an optional sign, then one or more
    /// decimal numbers each with a unit (`ns`, `us`/`µs`, `ms`, `s`, `m`,
    /// `h`); `0` alone is zero. Empty when `s` is not one. Public: the
    /// ingestion runtime's `FC_INGESTION_*` windows are Go durations too.
    public static Optional<Duration> parseGoDuration(String s) {
        if (s == null) return Optional.empty();
        String v = s;
        boolean negative = false;
        if (v.startsWith("-") || v.startsWith("+")) {
            negative = v.charAt(0) == '-';
            v = v.substring(1);
        }
        if (v.equals("0")) return Optional.of(Duration.ZERO);
        if (v.isEmpty()) return Optional.empty();
        Matcher m = UNIT.matcher(v);
        BigDecimal nanos = BigDecimal.ZERO;
        int at = 0;
        while (at < v.length()) {
            if (!m.find(at) || m.start() != at) return Optional.empty();
            String number = m.group(1);
            if (number.isEmpty() || number.equals(".")) return Optional.empty();
            BigDecimal unit = switch (m.group(2)) {
                case "ns" -> BigDecimal.ONE;
                case "us", "µs", "μs" -> BigDecimal.valueOf(1_000L);
                case "ms" -> BigDecimal.valueOf(1_000_000L);
                case "s" -> BigDecimal.valueOf(1_000_000_000L);
                case "m" -> BigDecimal.valueOf(60_000_000_000L);
                default -> BigDecimal.valueOf(3_600_000_000_000L); // "h", the pattern's last unit
            };
            nanos = nanos.add(new BigDecimal(number.startsWith(".") ? "0" + number : number).multiply(unit));
            at = m.end();
        }
        long n;
        try {
            n = nanos.setScale(0, RoundingMode.DOWN).longValueExact();
        } catch (ArithmeticException e) {
            return Optional.empty(); // Go: "invalid duration" on overflow
        }
        Duration d = Duration.ofNanos(n);
        return Optional.of(negative ? d.negated() : d);
    }

    private static Duration positiveOr(Duration d, Duration def) {
        return d == null || d.isZero() || d.isNegative() ? def : d;
    }
}
