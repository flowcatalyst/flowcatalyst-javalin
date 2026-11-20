package io.flowcatalyst.platform.shared.payloadstore;

import java.time.LocalDate;
import java.util.Optional;

/// The object keys of the payload store (Go hand-off section 4.1):
///
/// ```
/// v1/<client segment>/<yyyy-mm-dd>/<segment id>
/// ```
///
/// A key is relative to the store's prefix: 1 to [#MAX_KEY_LENGTH] characters,
/// non-empty segments separated by `/`, none of them `.` or `..`, each made only of
/// `A-Z a-z 0-9 . _ -`. So a key never holds a colon (the reference's separator), a
/// leading or trailing `/`, `//` or a backslash, and the same rule keeps a file store
/// inside its directory.
public final class PayloadKeys {

    /// The longest key a reference may name. A key this package writes is about 45
    /// characters.
    public static final int MAX_KEY_LENGTH = 512;

    /// The first segment of every key, and the first field of every reference.
    static final String VERSION = "v1";

    /// The client segment for no client, or a client id that could not be a key segment.
    static final String NO_CLIENT = "_";

    private PayloadKeys() {
    }

    /// Why `key` is not a key of the grammar above, or empty when it is one.
    public static Optional<String> problem(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return Optional.of("key length " + (key == null ? 0 : key.length()) + " out of range 1 to " + MAX_KEY_LENGTH);
        }
        for (String seg : key.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return Optional.of("key has an empty, . or .. segment");
            }
            for (int i = 0; i < seg.length(); i++) {
                if (!keyChar(seg.charAt(i))) {
                    return Optional.of("key holds a character outside [A-Za-z0-9._-]");
                }
            }
        }
        return Optional.empty();
    }

    /// The client's part of a segment key: the client id when it is 1 to 64 characters of
    /// `A-Z a-z 0-9 _ -` (no `.`), otherwise `_`. `client_id` on the messaging tables
    /// comes from unchecked SDK input, hence the fallback; `null` (no client) is `_`.
    public static String clientSegment(String clientId) {
        if (clientId == null || clientId.isEmpty() || clientId.length() > 64) {
            return NO_CLIENT;
        }
        for (int i = 0; i < clientId.length(); i++) {
            char c = clientId.charAt(i);
            if (c == '.' || !keyChar(c)) {
                return NO_CLIENT;
            }
        }
        return clientId;
    }

    /// The key of a segment written on `writeDate` (the UTC date of the write, not the
    /// owner's `created_at`) for `clientId`.
    static String segmentKey(String clientId, LocalDate writeDate, String segmentId) {
        return VERSION + "/" + clientSegment(clientId) + "/" + writeDate + "/" + segmentId;
    }

    private static boolean keyChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '_' || c == '-' || c == '.';
    }
}
