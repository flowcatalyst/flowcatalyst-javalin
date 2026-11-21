package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// A duration in a definition, written as ISO 8601 (`"PT10S"`, `"PT5M"`,
/// `"P1D"`) as definition files write it (`docs/spec/ingestion.md` §2.6).
///
/// Held as nanoseconds in a `long` with Go's arithmetic: each part is
/// bounded on its own and the sum wraps as Go's `time.Duration` does, so a
/// value Go reads as out of range for a field is out of range here too, and
/// the field's own bound refuses it with the same message.
///
/// @param nanos the length; never negative from [#parse], but any `long` is held
public record IsoDuration(long nanos) {

    /// Days, hours, minutes, seconds with up to nine decimals; case does not
    /// matter, Unicode case folding included (Go's `(?i)` folds `ſ` to `s`).
    private static final Pattern FORM = Pattern.compile(
            "P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)(?:\\.(\\d{1,9}))?S)?)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final long SECOND = 1_000_000_000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;
    private static final long[] UNITS = {DAY, HOUR, MINUTE, SECOND};

    public static IsoDuration ofSeconds(long seconds) {
        return new IsoDuration(seconds * SECOND);
    }

    public static IsoDuration ofMillis(long millis) {
        return new IsoDuration(millis * 1_000_000L);
    }

    /// Why a text is not a duration.
    public sealed interface Invalid {

        String input();

        /// The message a definition's decoding answers, Go's words.
        String message();

        /// Not of the form, or `P`, or ending in `T`.
        record NotADuration(String input) implements Invalid {
            @Override
            public String message() {
                return GoText.quote(input) + " is not a duration such as PT30S";
            }
        }

        /// A part too large for nanoseconds in a `long`.
        record TooLong(String input) implements Invalid {
            @Override
            public String message() {
                return GoText.quote(input) + " is too long";
            }
        }
    }

    /// Reads an ISO 8601 duration of days, hours, minutes and seconds; a
    /// negative one is not of the form.
    public static Result<IsoDuration, Invalid> parse(String s) {
        Matcher m = FORM.matcher(s);
        if (!m.matches() || s.equals("P") || s.toUpperCase(Locale.ROOT).endsWith("T")) {
            return Result.err(new Invalid.NotADuration(s));
        }
        long d = 0;
        for (int i = 0; i < UNITS.length; i++) {
            String part = m.group(i + 1);
            if (part == null) continue;
            long n;
            try {
                n = Long.parseLong(part);
            } catch (NumberFormatException e) {
                return Result.err(new Invalid.TooLong(s));
            }
            if (n > (1L << 62) / UNITS[i]) {
                return Result.err(new Invalid.TooLong(s));
            }
            d += n * UNITS[i]; // wraps as Go's does
        }
        String frac = m.group(5);
        if (frac != null) {
            d += Long.parseLong((frac + "000000000").substring(0, 9));
        }
        return Result.ok(new IsoDuration(d));
    }

    /// The text a definition writes: as Java's `Duration` prints it, hours
    /// and not days (`PT24H`), `PT0S` for zero, seconds with as many decimals
    /// as they need (`PT1.5S`). A negative length prints only its parts above
    /// zero, as Go's does (`-1h` prints `PT`).
    @Override
    public String toString() {
        long t = nanos;
        if (t == 0) return "PT0S";
        StringBuilder b = new StringBuilder("PT");
        long h = t / HOUR;
        if (h > 0) b.append(h).append('H');
        t %= HOUR;
        long m = t / MINUTE;
        if (m > 0) b.append(m).append('M');
        t %= MINUTE;
        if (t > 0) {
            // Go: strconv.FormatFloat(d.Seconds(), 'f', -1, 64), where Seconds()
            // is float64(whole) + float64(fraction)/1e9.
            double seconds = (double) (t / SECOND) + (double) (t % SECOND) / 1e9;
            b.append(GoJson.shortest(seconds).toPlainString()).append('S');
        }
        return b.toString();
    }
}
