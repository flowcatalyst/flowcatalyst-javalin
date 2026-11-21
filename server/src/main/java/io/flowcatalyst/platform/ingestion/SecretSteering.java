package io.flowcatalyst.platform.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/// What a definition about to be saved does with the runtime's identity and
/// with secrets, judged against what it replaces (`docs/spec/ingestion.md`
/// §2.9, owner rulings R4a and R4d). These are the facts the authoring check
/// (who may save the change, a later slice of the port with the permissions)
/// asks for: whether the source is read with the runtime fleet's own cloud
/// identity, whether it accepts any sftp host key, and whether it steers the
/// secrets it names somewhere new.
public final class SecretSteering {

    private SecretSteering() {
    }

    /// A definition about to be saved (created, saved as a version, applied by
    /// a set, or tried by a test), with what it replaces.
    ///
    /// @param current  the ingestion's stored definition; `null` for a create
    /// @param live     the live version's definition; `null` while nothing is live (and for a create)
    /// @param next     the definition being saved
    /// @param supplied the secrets whose values the same write gives: the author's
    ///                 own, which never count as steered
    public record Change(Definition current, Definition live, Definition next, List<String> supplied) {
        public Change {
            Objects.requireNonNull(next, "next");
            supplied = List.copyOf(supplied);
        }
    }

    /// An sqs or s3 source without a credential, read with the runtime's own identity.
    public static boolean usesRuntimeIdentity(Source src) {
        return switch (src) {
            case Source.Sqs s -> s.credential() == null;
            case Source.S3 s -> s.credential() == null;
            case null -> false;
            case Source.Http _, Source.Sftp _, Source.RabbitMq _, Source.DatabasePoll _, Source.ApiPoll _, Source.Custom _,
                 Source.Configured _ -> false;
        };
    }

    /// An sftp source that connects without checking who the server is.
    public static boolean acceptsAnyHostKey(Source src) {
        return src instanceof Source.Sftp s && s.acceptAnyHostKey();
    }

    /// Whether `next`, which names secrets, sends them somewhere other than
    /// `live` does: another kind, another outbound address, another set of
    /// secret names, or (an extension's kind, whose settings all count as
    /// secret names) other settings.
    public static boolean steersSecrets(Definition live, Definition next) {
        return steersSecretsExcept(live, next, List.of());
    }

    /// [#steersSecrets] for a write that supplies the values of the secrets in
    /// `supplied`: those are the author's own and are left out of the
    /// comparison. A write that supplies every secret it names steers none.
    public static boolean steersSecretsExcept(Definition live, Definition next, List<String> supplied) {
        List<String> nextNames = without(SecretSlots.secretNames(next.source()), supplied);
        if (nextNames.isEmpty()) return false;
        if (!SourceKinds.runKind(live.source()).equals(SourceKinds.runKind(next.source()))) return true;
        if (live.source() instanceof Source.Custom lc) {
            Map<String, SettingValue> nextSettings = next.source() instanceof Source.Custom nc ? nc.settings() : Map.of();
            List<String> own = new ArrayList<>();
            nextSettings.forEach((k, v) -> {
                if (v instanceof SettingValue.Text t && supplied.contains(t.value())) own.add(k);
            });
            return !settingsWithout(lc.settings(), supplied, own).equals(settingsWithout(nextSettings, supplied, own));
        }
        if (!addressValues(live.source()).equals(addressValues(next.source()))) return true;
        return !new TreeSet<>(without(SecretSlots.secretNames(live.source()), supplied)).equals(new TreeSet<>(nextNames));
    }

    private static List<String> without(List<String> names, List<String> except) {
        return names.stream().filter(n -> !except.contains(n)).toList();
    }

    /// An extension's settings without the secrets the write supplies, so that
    /// giving a secret does not read as changing the other settings: a setting
    /// whose new value is supplied (`own`) goes on both sides, whatever it held.
    private static Map<String, SettingValue> settingsWithout(Map<String, SettingValue> settings, List<String> supplied, List<String> own) {
        Map<String, SettingValue> out = new java.util.TreeMap<>(SettingValue.GO_KEY_ORDER);
        settings.forEach((k, v) -> {
            if (own.contains(k)) return;
            switch (v) {
                case SettingValue.Text t -> {
                    if (!supplied.contains(t.value())) out.put(k, v); // else the author's own secret
                }
                case SettingValue.ListOf l -> out.put(k, new SettingValue.ListOf(l.items().stream()
                        .filter(i -> !(i instanceof SettingValue.Text t && supplied.contains(t.value()))).toList()));
                case SettingValue.Number _, SettingValue.Bool _, SettingValue.Null _, SettingValue.Obj _ -> out.put(k, v);
            }
        });
        return out;
    }

    /// A source's outbound addresses as written, field by field.
    static List<String> addressValues(Source src) {
        return SourceAddressGuard.sourceAddresses(src).stream().map(a -> a.field() + "=" + a.value()).toList();
    }
}
