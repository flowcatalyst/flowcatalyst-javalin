package io.flowcatalyst.platform.shared.secretref;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/// The `FC_SECRET_REFERENCE_ALLOW` matcher (`docs/spec/secret-references.md`
/// §2, the pinned table in `AllowEntriesTest`).
///
/// - An entry **without** a placeholder is a raw text prefix of the whole
///   reference (it also admits sibling names: `aws-sm://prod/data` admits
///   `aws-sm://prod/data-admin/x`).
/// - An entry with `{app}` and/or `{client}` matches when each placeholder,
///   which must stand as a whole path segment of the entry (after a `/`,
///   before a `/` or the end), meets exactly one whole segment of the
///   reference (up to the next `/` or `#`) equal to the owner's value. A
///   placeholder the owner did not supply never matches; nor does an owner
///   value holding a `/`, nor a segment that is empty, `.` or `..`.
/// - `anyOwner` (the pre-check, before the row is known) lets a placeholder
///   meet any non-empty segment that is not `.` or `..`.
/// - An ARN reference is matched on its text: allowing by name does not allow
///   by ARN.
final class AllowEntries {

    private static final Logger LOG = LoggerFactory.getLogger(AllowEntries.class);

    static final String APP = "{app}";
    static final String CLIENT = "{client}";

    private AllowEntries() {
    }

    static boolean hasPlaceholder(String entry) {
        return entry.contains(APP) || entry.contains(CLIENT);
    }

    /// The first placeholder in `s` at or after `from`: its start and text,
    /// or `null` when there is none.
    private record Placeholder(int at, String text) {
    }

    private static Placeholder next(String s) {
        int a = s.indexOf(APP);
        int c = s.indexOf(CLIENT);
        if (a < 0 && c < 0) return null;
        if (c < 0 || (a >= 0 && a < c)) return new Placeholder(a, APP);
        return new Placeholder(c, CLIENT);
    }

    /// Whether `entry` admits `ref` for `owner` (see the class doc).
    static boolean matches(String entry, String ref, SecretOwner owner, boolean anyOwner) {
        if (entry == null || ref == null) return false;
        if (!hasPlaceholder(entry)) return ref.startsWith(entry);
        String rest = entry;
        String remaining = ref;
        while (true) {
            Placeholder p = next(rest);
            if (p == null) return remaining.startsWith(rest);
            String literal = rest.substring(0, p.at());
            String after = rest.substring(p.at() + p.text().length());
            if (!literal.endsWith("/") || (!after.isEmpty() && after.charAt(0) != '/') || !remaining.startsWith(literal)) {
                return false;
            }
            remaining = remaining.substring(literal.length());
            int end = segmentEnd(remaining);
            String segment = remaining.substring(0, end);
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
            if (!anyOwner) {
                String value = APP.equals(p.text()) ? owner.application() : owner.client();
                if (value == null || value.isEmpty() || value.contains("/") || !segment.equals(value)) return false;
            }
            remaining = remaining.substring(end);
            rest = after;
        }
    }

    /// The index of the first `/` or `#` in `s`, or its length.
    private static int segmentEnd(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '/' || ch == '#') return i;
        }
        return s.length();
    }

    /// Whether every placeholder of `entry` stands as a whole path segment.
    static boolean wellFormed(String entry) {
        String rest = entry;
        while (true) {
            Placeholder p = next(rest);
            if (p == null) return true;
            String after = rest.substring(p.at() + p.text().length());
            if (!rest.substring(0, p.at()).endsWith("/") || (!after.isEmpty() && after.charAt(0) != '/')) return false;
            rest = after;
        }
    }

    /// One WARN per entry that admits more than its author likely meant: a
    /// plain entry not ending in `/` (it admits sibling names), or a
    /// placeholder that is not a whole path segment (it never matches). Does
    /// not change how anything matches.
    static void warnLoose(List<String> allow) {
        for (String e : allow) {
            if (!hasPlaceholder(e) && !e.endsWith("/")) {
                LOG.atWarn().setMessage("FC_SECRET_REFERENCE_ALLOW entry has no placeholder and does not end in '/': "
                                + "it also admits sibling names (an entry 'aws-sm://prod/data' admits "
                                + "'aws-sm://prod/data-admin/x'); end it with '/' or scope it with {app}/{client}")
                        .addKeyValue("entry", e).log();
            } else if (hasPlaceholder(e) && !wellFormed(e)) {
                LOG.atWarn().setMessage("FC_SECRET_REFERENCE_ALLOW entry has a {app}/{client} placeholder that is not "
                                + "a whole path segment: it never matches; write it between slashes, e.g. 'aws-sm://prod/{app}/'")
                        .addKeyValue("entry", e).log();
            }
        }
    }
}
