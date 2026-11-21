package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/// An extension kind's settings checked against the fields a live runtime
/// reports for the kind (`docs/spec/ingestion.md` §11.4; Go `config_schema.go`
/// `CheckSettings`), as the runtime checks them before it builds the route: a
/// setting the kind does not have, a required one missing or blank, a value
/// that is not what its field holds. A blank text is not given (forms send
/// what was left empty as `""`), except for a multi-line field. Problems are
/// at `config.<name>`: first the settings the kind does not have, by name,
/// then the fields in the order the runtime reported them.
public final class SettingsCheck {

    private static final Pattern DIGITS = Pattern.compile("-?[0-9]{1,18}");

    private SettingsCheck() {
    }

    /// What the live runtimes say of an extension kind's settings (Go `KindSchema`).
    ///
    /// @param fields  the kind's settings; empty when not checked
    /// @param checked a live runtime reports the kind with a field list. False:
    ///                the platform cannot check a value's settings, stores it with a
    ///                `SCHEMA_UNCHECKED` warning, and the runtime checks it before it
    ///                builds the route
    public record KindSchema(List<SettingField> fields, boolean checked) {
        public KindSchema {
            fields = List.copyOf(fields);
        }

        public static KindSchema unchecked() {
            return new KindSchema(List.of(), false);
        }
    }

    public static Problems check(List<SettingField> fields, Map<String, SettingValue> settings) {
        List<Problems.FieldError> out = new ArrayList<>();
        List<String> names = new ArrayList<>(settings.keySet());
        names.sort(SettingValue.GO_KEY_ORDER);
        for (String name : names) {
            if (fields.stream().noneMatch(f -> f.name().equals(name))) {
                out.add(invalid(name, "is not a setting of the kind"));
            }
        }
        for (SettingField f : fields) {
            SettingValue value = settings.get(f.name());
            Optional<SettingField.Type> type = typeOf(f);
            boolean multiline = type.isPresent() && type.get() == SettingField.Type.MULTILINE;
            boolean blank = value instanceof SettingValue.Text(String t) && GoText.isBlank(t) && !multiline;
            if (value == null || value instanceof SettingValue.Null || blank) {
                if (f.required() && f.defaultValue() == null) out.add(invalid(f.name(), "is required"));
                continue;
            }
            String problem = type.map(t -> problem(t, f, value)).orElse("");
            if (!problem.isEmpty()) out.add(invalid(f.name(), problem));
        }
        return new Problems(out);
    }

    private static Problems.FieldError invalid(String name, String message) {
        return new Problems.FieldError("config." + name, Problems.Code.INVALID, message);
    }

    /// The field's type as the contract names it, exactly (a type the
    /// platform does not know checks nothing).
    private static Optional<SettingField.Type> typeOf(SettingField f) {
        return Arrays.stream(SettingField.Type.values()).filter(t -> t.name().equals(f.type())).findFirst();
    }

    /// What is wrong with `value` for the field, `""` for nothing.
    private static String problem(SettingField.Type type, SettingField f, SettingValue value) {
        boolean isText = value instanceof SettingValue.Text;
        String text = value instanceof SettingValue.Text(String t) ? t : "";
        return switch (type) {
            case TEXT -> !isText ? "must be text" : matches(f, text) ? "" : ruleOr(f, "must match " + orEmpty(f.pattern()));
            case MULTILINE -> isText ? "" : "must be text";
            case INTEGER -> integer(f, value);
            case BOOLEAN -> value instanceof SettingValue.Bool ? "" : "must be true or false";
            case DURATION -> switch (IsoDuration.parse(text)) {
                case Result.Ok<IsoDuration, IsoDuration.Invalid>(IsoDuration d) -> isText ? durationBounds(f, d) : "must be a duration such as PT30S";
                case Result.Err<IsoDuration, IsoDuration.Invalid> _ -> "must be a duration such as PT30S";
            };
            case URL -> {
                Optional<GoUrl> u = GoUrl.parse(text);
                yield !isText || u.isEmpty() || !(u.get().scheme().equals("http") || u.get().scheme().equals("https"))
                        || u.get().host().isEmpty() ? "must be an http or https address" : "";
            }
            case SECRET -> !isText || GoText.isBlank(text) ? "must be a secret's name, such as api-password" : "";
            case CHOICE -> !isText || !f.choices().contains(text) ? "must be one of " + String.join(", ", f.choices()) : "";
            case LIST -> list(f, value);
        };
    }

    private static String integer(SettingField f, SettingValue value) {
        final String whole = "must be a whole number";
        long n;
        switch (value) {
            case SettingValue.Number(double x) -> {
                if (x != Math.rint(x) || x > 1e18 || x < -1e18) return whole;
                n = (long) x;
            }
            case SettingValue.Text(String x) -> {
                if (!DIGITS.matcher(x).matches()) return whole;
                n = Long.parseLong(x);
            }
            case SettingValue.Bool _, SettingValue.Null _, SettingValue.ListOf _, SettingValue.Obj _ -> {
                return whole;
            }
        }
        OptionalLong low = parseBound(f.min());
        if (low.isPresent() && n < low.getAsLong()) return ruleOr(f, rangeText(f.min(), f.max()));
        OptionalLong high = parseBound(f.max());
        if (high.isPresent() && n > high.getAsLong()) return ruleOr(f, rangeText(f.min(), f.max()));
        return "";
    }

    private static String durationBounds(SettingField f, IsoDuration d) {
        if (f.min() != null && IsoDuration.parse(f.min()) instanceof Result.Ok<IsoDuration, IsoDuration.Invalid>(IsoDuration low)
                && d.nanos() < low.nanos()) {
            return ruleOr(f, rangeText(f.min(), f.max()));
        }
        if (f.max() != null && IsoDuration.parse(f.max()) instanceof Result.Ok<IsoDuration, IsoDuration.Invalid>(IsoDuration high)
                && d.nanos() > high.nanos()) {
            return ruleOr(f, rangeText(f.min(), f.max()));
        }
        return "";
    }

    private static String list(SettingField f, SettingValue value) {
        if (!(value instanceof SettingValue.ListOf(List<SettingValue> items))) return "must be a list of text";
        OptionalLong low = parseBound(f.min());
        String hold = "must hold " + trimPrefix(rangeText(f.min(), f.max()), "must be ") + " items";
        if (low.isPresent() && items.size() < low.getAsLong()) return hold;
        OptionalLong high = parseBound(f.max());
        if (high.isPresent() && items.size() > high.getAsLong()) return hold;
        for (int i = 0; i < items.size(); i++) {
            SettingValue item = items.get(i);
            if (!(item instanceof SettingValue.Text(String text))) {
                return "item " + (i + 1) + " (" + goV(item) + ") " + ruleOr(f, "must be text");
            }
            if (!matches(f, text)) {
                return "item " + (i + 1) + " (" + text + ") " + ruleOr(f, "must match " + orEmpty(f.pattern()));
            }
        }
        return "";
    }

    /// Whether the whole text matches the field's pattern, read as Go reads it
    /// ([Re2]). A pattern Go cannot compile is not checked here (the runtime
    /// still checks it), and neither is one this port does not read as Go
    /// does, nor a match that does not finish in its bound.
    static boolean matches(SettingField f, String text) {
        if (f.pattern() == null) return true;
        return switch (Re2.compile("^(?:" + f.pattern() + ")$")) {
            case Re2.Reading.Refused _, Re2.Reading.Unread _ -> true;
            case Re2.Reading.Java(Pattern p) -> Re2.find(p, text).orElse(true);
        };
    }

    private static String ruleOr(SettingField f, String plain) {
        return f.rule() != null && !f.rule().isEmpty() ? f.rule() : plain;
    }

    /// Go's `strconv.ParseInt(s, 10, 64)`: an optional sign and ASCII digits
    /// that fit in 64 bits.
    static OptionalLong parseBound(String s) {
        if (s == null || s.isEmpty()) return OptionalLong.empty();
        int start = s.charAt(0) == '+' || s.charAt(0) == '-' ? 1 : 0;
        if (start == s.length()) return OptionalLong.empty();
        for (int i = start; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(s.charAt(0) == '+' ? s.substring(1) : s));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    private static String rangeText(String low, String high) {
        if (low != null && high != null) return "must be " + low + " to " + high;
        if (low != null) return "must be at least " + low;
        return "must be at most " + orEmpty(high);
    }

    private static String trimPrefix(String s, String prefix) {
        return s.startsWith(prefix) ? s.substring(prefix.length()) : s;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    /// Go's `%v` of a value decoded into `any`: text as it is, a number as
    /// `%g` with the shortest digits (`1e+06`, `1.5`), `<nil>`, a list as
    /// `[a b]`, an object as `map[k:v ...]` by key.
    static String goV(SettingValue v) {
        return switch (v) {
            case SettingValue.Text(String t) -> t;
            case SettingValue.Bool(boolean b) -> Boolean.toString(b);
            case SettingValue.Null _ -> "<nil>";
            case SettingValue.Number(double d) -> goG(d);
            case SettingValue.ListOf(List<SettingValue> items) -> items.stream().map(SettingsCheck::goV)
                    .collect(Collectors.joining(" ", "[", "]"));
            case SettingValue.Obj(Map<String, SettingValue> members) -> members.entrySet().stream()
                    .map(e -> e.getKey() + ":" + goV(e.getValue())).collect(Collectors.joining(" ", "map[", "]"));
        };
    }

    /// `strconv.FormatFloat(d, 'g', -1, 64)`: the shortest digits, in
    /// exponent form when the exponent is below -4 or at least 6 (`e+06`, two
    /// digits at least).
    static String goG(double d) {
        if (d == 0) return Double.doubleToRawLongBits(d) < 0 ? "-0" : "0";
        BigDecimal s = GoJson.shortest(d);
        String digits = s.unscaledValue().abs().toString();
        int exp = digits.length() - 1 - s.scale();
        StringBuilder b = new StringBuilder();
        if (d < 0) b.append('-');
        if (exp < -4 || exp >= 6) {
            b.append(digits.charAt(0));
            if (digits.length() > 1) b.append('.').append(digits, 1, digits.length());
            int e = Math.abs(exp);
            b.append('e').append(exp < 0 ? '-' : '+').append(e < 10 ? "0" + e : Integer.toString(e));
            return b.toString();
        }
        return b.append(s.abs().toPlainString()).toString();
    }
}
