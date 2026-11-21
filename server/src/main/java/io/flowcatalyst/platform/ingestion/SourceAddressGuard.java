package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The outbound guard on a source's addresses (`docs/spec/ingestion.md` §4.3,
/// owner ruling R4b): the hosts a definition makes the runtime connect to (an
/// api-poll URL and its login or token URL, an sftp host, a RabbitMQ URI, a
/// database's JDBC URL, a URL in an extension's settings). Checked when a
/// definition is validated, so every save and every test of an unsaved
/// definition refuses the same addresses; and on its own for a saved
/// definition that is tested ([#checkSourceAddresses]). The runtime checks the
/// address it actually connects to as well, after DNS, which this cannot see.
///
/// Unlike a delivery target, a source may live on a private network (an
/// on-premises database is the normal case), so RFC 1918, unique-local and
/// carrier-grade NAT addresses are allowed. Never allowed: loopback and
/// `localhost`, link-local (169.254.0.0/16 and fe80::/10, which hold the cloud
/// metadata services), unspecified and multicast addresses, the metadata
/// addresses outside link-local, the metadata host names, and a host written
/// as numbers only (`2130706433`, `0x7f.1`, `127.1`), which some resolvers read
/// as an address. Host names are not resolved.
///
/// This port had no outbound address guard to reuse: its delivery URLs are
/// checked as `http(s)://` only (owner ruling 2026-09-25, `docs/backlog.md`),
/// so the rules here are Go's `netguard` address check with private networks
/// allowed, plus `sourceguard.go`'s own, written out.
public final class SourceAddressGuard {

    private SourceAddressGuard() {
    }

    /// The names cloud providers give their instance metadata services.
    static final List<String> METADATA_HOSTS = List.of(
            "metadata", "metadata.google.internal", "metadata.goog",
            "instance-data", "instance-data.ec2.internal",
            "metadata.azure.internal", "metadata.tencentyun.com", "metadata.platformequinix.com");

    /// Metadata addresses outside link-local, which the private-network
    /// allowance would otherwise let through.
    static final List<GoAddr> METADATA_ADDRESSES = List.of(
            GoAddr.parse("100.100.100.200").orElseThrow(), // Alibaba Cloud
            GoAddr.parse("fd00:ec2::254").orElseThrow()); // AWS, IPv6

    private static final Pattern NUMERIC_LABEL = Pattern.compile("0x[0-9a-f]*|[0-9]+");

    /// Why the runtime may not be sent to a host.
    public sealed interface Refusal {

        /// The reason, as the problem of the field says it ("is not allowed: " + this).
        String reason();

        /// Nothing was given.
        record NoHost() implements Refusal {
            @Override
            public String reason() {
                return "must name a host";
            }
        }

        /// The policy says no.
        record Blocked(String reason) implements Refusal {
        }
    }

    /// Whether the runtime may be sent to `host`, a bare name or address (an
    /// IPv6 one with or without brackets). Ok carries the host as it was
    /// judged: lower-cased, trimmed, without brackets or a final dot.
    public static Result<String, Refusal> checkSourceHost(String host) {
        String h = GoText.toLower(GoText.trimSpace(host));
        if (h.startsWith("[")) h = h.substring(1);
        if (h.endsWith("]")) h = h.substring(0, h.length() - 1);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return Result.err(new Refusal.NoHost());
        if (h.equals("localhost") || h.endsWith(".localhost")) {
            return Result.err(new Refusal.Blocked(h + " is the runtime's own machine"));
        }
        if (METADATA_HOSTS.contains(h)) {
            return Result.err(new Refusal.Blocked(h + " is a cloud metadata service"));
        }
        Optional<GoAddr> parsed = GoAddr.parse(h);
        if (parsed.isPresent()) {
            GoAddr ip = parsed.get();
            if (METADATA_ADDRESSES.contains(ip.unmap().withoutZone())) {
                return Result.err(new Refusal.Blocked(ip + " is a cloud metadata address"));
            }
            String judged = h;
            return checkIp(ip).<Result<String, Refusal>>map(Result::err).orElseGet(() -> Result.ok(judged));
        }
        boolean allNumeric = true;
        for (String label : h.split("\\.", -1)) {
            if (!NUMERIC_LABEL.matcher(label).matches()) {
                allNumeric = false;
                break;
            }
        }
        if (allNumeric) {
            return Result.err(new Refusal.Blocked(h + " is a number, not a host name or a plain IP address"));
        }
        return Result.ok(h);
    }

    /// Go's `netguard` address check with private networks allowed and
    /// loopback not: why `ip` may not be dialled, or nothing.
    static Optional<Refusal> checkIp(GoAddr addr) {
        GoAddr ip = addr.unmap();
        if (ip.isUnspecified()) return blocked(ip + " is the unspecified address");
        if (ip.isMulticast() || ip.isInterfaceLocalMulticast()) return blocked(ip + " is a multicast address");
        if (ip.isLinkLocalUnicast()) return blocked(ip + " is a link-local address");
        if (ip.equals(METADATA_ADDRESSES.get(1))) return blocked(ip + " is the cloud metadata address");
        if (ip.isLoopback()) return blocked(ip + " is a loopback address");
        return Optional.empty(); // private, reserved and public addresses alike
    }

    private static Optional<Refusal> blocked(String reason) {
        return Optional.of(new Refusal.Blocked(reason));
    }

    /// One outbound address of a source: the field it is in, the value as
    /// written, and the hosts it names.
    ///
    /// @param unreadable why no host could be read from the value; `null` when hosts were read
    public record SourceAddress(String field, String value, List<String> hosts, String unreadable) {
        public SourceAddress {
            hosts = List.copyOf(hosts);
        }
    }

    /// The outbound addresses of `src`. An http source is pushed to, and s3
    /// and sqs name AWS regions, so they have none; nor has a reference,
    /// whose addresses are in its entry. A URL whose host cannot be read is
    /// left to the shape check.
    public static List<SourceAddress> sourceAddresses(Source src) {
        List<SourceAddress> out = new ArrayList<>();
        switch (src) {
            case Source.Sftp s -> out.add(new SourceAddress("source.host", s.host(), List.of(s.host()), null));
            case Source.RabbitMq s -> addUrl(out, "source.uri", s.uri());
            case Source.DatabasePoll s -> {
                Result<List<String>, String> hosts = jdbcHosts(s.jdbcUrl());
                switch (hosts) {
                    case Result.Ok<List<String>, String>(List<String> h) -> out.add(new SourceAddress("source.jdbcUrl", s.jdbcUrl(), h, null));
                    case Result.Err<List<String>, String>(String why) -> out.add(new SourceAddress("source.jdbcUrl", s.jdbcUrl(), List.of(), why));
                }
            }
            case Source.ApiPoll s -> {
                addUrl(out, "source.url", s.url());
                switch (s.auth()) {
                    case ApiAuth.ClientCredentials c -> addUrl(out, "source.auth.tokenUrl", c.tokenUrl());
                    case ApiAuth.Login l -> addUrl(out, "source.auth.url", l.url());
                    case ApiAuth.None _, ApiAuth.Basic _, ApiAuth.Bearer _, ApiAuth.ApiKey _ -> {
                        // no address of its own
                    }
                    case null -> {
                        // no auth given: the shape check says so
                    }
                }
            }
            case Source.Custom c -> {
                // The platform does not know an extension's settings; a value that is
                // an absolute URL is treated as an address.
                for (Map.Entry<String, SettingValue> e : c.settings().entrySet()) {
                    for (String text : settingTexts(e.getValue())) {
                        GoUrl.parse(text).filter(u -> !u.scheme().isEmpty() && !u.host().isEmpty())
                                .ifPresent(u -> out.add(new SourceAddress("source.settings." + e.getKey(), text, List.of(u.hostname()), null)));
                    }
                }
            }
            case Source.Http _, Source.S3 _, Source.Sqs _, Source.Configured _ -> {
                // pushed to, an AWS region, or settings not in the definition
            }
            case null -> {
                // no source given
            }
        }
        return out;
    }

    private static void addUrl(List<SourceAddress> out, String field, String raw) {
        GoUrl.parse(raw).filter(u -> !u.hostname().isEmpty())
                .ifPresent(u -> out.add(new SourceAddress(field, raw, List.of(u.hostname()), null)));
    }

    /// The text in a setting's value: the value itself, or the text items of a list.
    static List<String> settingTexts(SettingValue v) {
        return switch (v) {
            case SettingValue.Text t -> List.of(t.value());
            case SettingValue.ListOf l -> l.items().stream()
                    .filter(SettingValue.Text.class::isInstance).map(i -> ((SettingValue.Text) i).value()).toList();
            case SettingValue.Number _, SettingValue.Bool _, SettingValue.Null _, SettingValue.Obj _ -> List.of();
        };
    }

    /// The save-time check of every outbound address of `src`, reported at
    /// its field. An empty host is the shape check's to report.
    public static Problems checkSourceAddresses(Source src) {
        DefinitionValidator v = new DefinitionValidator();
        addresses(v, src);
        return v.problems();
    }

    static void addresses(DefinitionValidator v, Source src) {
        if (src == null) return;
        for (SourceAddress a : sourceAddresses(src)) {
            if (a.unreadable() != null) {
                v.add(a.field(), Problems.Code.INVALID, a.unreadable());
                continue;
            }
            for (String h : a.hosts()) {
                if (GoText.isBlank(h)) continue;
                if (checkSourceHost(h) instanceof Result.Err<String, Refusal>(Refusal why)) {
                    v.add(a.field(), Problems.Code.INVALID, "is not allowed: " + why.reason());
                    break;
                }
            }
        }
        if (src instanceof Source.DatabasePoll p) {
            unsafeJdbcProperty(p.jdbcUrl()).ifPresent(prop -> v.add("source.jdbcUrl", Problems.Code.INVALID,
                    "may not set " + prop + ": it makes the driver load code or read or write files on the runtime"));
        }
    }

    // ── JDBC URLs ──────────────────────────────────────────────────────────

    /// Go's RE2 `\s` is `[\t\n\f\r ]`; Java's also takes `\x0B`. Its `(?i)`
    /// folds Unicode as UNICODE_CASE does.
    private static final String S = "[\\t\\n\\f\\r ]";
    private static final Pattern JDBC_HOST_PROPERTY = Pattern.compile(
            "(?:^|[;?&(])" + S + "*(?iu:host|servername|server)" + S + "*=" + S + "*([^;&)\\t\\n\\f\\r ]+)");
    /// Go's `\b` is a boundary of ASCII word characters, case folding aside.
    private static final Pattern ORACLE_HOST = Pattern.compile(
            "(?<![0-9A-Za-z_])(?iu:host)" + S + "*=" + S + "*([^)\\t\\n\\f\\r ]+)");
    private static final Pattern JDBC_PROPERTY = Pattern.compile("[;?&(]" + S + "*([A-Za-z][A-Za-z0-9_.]*)" + S + "*=");

    static final String UNREADABLE_JDBC =
            "must name the database server, as jdbc:<driver>://host:port/... (or Oracle's jdbc:oracle:thin:@host:port...)";

    /// The database hosts of a JDBC URL: the authority after `//` (one host or
    /// several, comma-separated, with or without ports, IPv6 in brackets, a SQL
    /// Server `\instance`), Oracle's `@host:port` and `(HOST=...)` forms,
    /// MySQL's `address=(host=...)` form, and `host` or `serverName`
    /// properties. A URL with no host to read (an embedded database, a file, an
    /// Oracle TNS alias) is refused with why; one not starting `jdbc:` has
    /// none (the shape check refuses it).
    static Result<List<String>, String> jdbcHosts(String raw) {
        if (!raw.startsWith("jdbc:")) return Result.ok(List.of());
        String rest = raw.substring(5);
        List<String> hosts = new ArrayList<>();
        if (GoText.toLower(rest).startsWith("oracle:")) {
            int at = rest.indexOf('@');
            if (at < 0) return Result.err(UNREADABLE_JDBC);
            String after = rest.substring(at + 1);
            if (after.contains("(")) {
                Matcher m = ORACLE_HOST.matcher(after);
                while (m.find()) hosts.add(m.group(1));
            } else if (after.indexOf(':') < 0 && after.indexOf('/') < 0) {
                return Result.err(UNREADABLE_JDBC); // a TNS alias: the host is in a tnsnames.ora on the runtime
            } else {
                String h = hostOf(after.startsWith("//") ? after.substring(2) : after);
                if (!h.isEmpty()) hosts.add(h);
            }
        } else {
            int slashes = rest.indexOf("//");
            if (slashes < 0) return Result.err(UNREADABLE_JDBC);
            String after = rest.substring(slashes + 2);
            String authority = after;
            int end = firstIndexOfAny(authority, "/?;");
            if (end >= 0) authority = authority.substring(0, end);
            if (!GoText.toLower(authority).startsWith("address=")) {
                for (String part : authority.split(",", -1)) {
                    int at = part.indexOf('@');
                    if (at >= 0) part = part.substring(at + 1);
                    int backslash = part.indexOf('\\');
                    String beforeInstance = backslash >= 0 ? part.substring(0, backslash) : part;
                    if (!beforeInstance.isEmpty()) part = beforeInstance;
                    String h = hostOf(part);
                    if (!h.isEmpty()) hosts.add(h);
                }
            }
            Matcher m = JDBC_HOST_PROPERTY.matcher(after);
            while (m.find()) hosts.add(m.group(1));
        }
        if (hosts.isEmpty()) return Result.err(UNREADABLE_JDBC);
        return Result.ok(List.copyOf(hosts));
    }

    /// The host of `host[:port][...]`; an IPv6 address in brackets is kept
    /// whole, an unclosed bracket is no host.
    static String hostOf(String s) {
        s = GoText.trimSpace(s);
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            return end > 0 ? s.substring(1, end) : "";
        }
        int i = firstIndexOfAny(s, ":/;");
        return i >= 0 ? s.substring(0, i) : s;
    }

    private static int firstIndexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return i;
        }
        return -1;
    }

    /// Driver properties that make a JDBC driver instantiate a class named in
    /// the URL, deserialize what the server sends, or read or write files on
    /// the runtime's machine. A polling source needs none of them.
    static final List<String> UNSAFE_JDBC_PROPERTIES = List.of(
            "socketfactory", "socketfactoryarg", "sslfactory", "sslfactoryarg", "sslhostnameverifier",
            "sslpasswordcallback", "authenticationpluginclassname", "loggerfile", "allowloadlocalinfile",
            "allowloadlocalinfileinpath", "allowurlinlocalinfile", "autodeserialize", "queryinterceptors",
            "statementinterceptors", "exceptioninterceptors", "connectionlifecycleinterceptors", "init");

    /// The first unsafe property the URL sets, as written.
    static Optional<String> unsafeJdbcProperty(String raw) {
        Matcher m = JDBC_PROPERTY.matcher(raw);
        while (m.find()) {
            if (UNSAFE_JDBC_PROPERTIES.contains(GoText.toLower(m.group(1)))) return Optional.of(m.group(1));
        }
        return Optional.empty();
    }
}
