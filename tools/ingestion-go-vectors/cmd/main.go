package main

// Differential vectors for the Java port of the ingestion model: Go's own
// answers (definition parse, re-marshal, Validate, Warnings; CheckSourceHost;
// url.Parse; ParseDuration and Duration.String; float formatting) for a corpus
// built from the Go tests' cases and mechanical mutations of them.

import (
	"bufio"
	"encoding/json"
	"fmt"
	"math"
	"net/netip"
	"net/url"
	"os"
	"sort"
	"strings"
	"time"

	ing "ingvec/ing"
)

const goodTarget = `{"code":"acme:orders:order:received","targetUrl":"https://hooks.example.com/orders","pool":"orders","mode":"IMMEDIATE","batchSize":100}`

func definition(source, split string) string {
	return `{"name":"Orders","source":` + source + `,"split":` + split + `,"target":` + goodTarget + `}`
}

func withTarget(source, split, target string) string {
	return `{"name":"Orders","source":` + source + `,"split":` + split + `,"target":` + target + `}`
}

type problem struct {
	Field   string `json:"field"`
	Code    string `json:"code"`
	Message string `json:"message"`
}

type defVector struct {
	In       string          `json:"in"`
	OK       bool            `json:"ok"`
	Err      string          `json:"err,omitempty"`
	JSON     string          `json:"json,omitempty"`
	Problems []problem       `json:"problems"`
	Warnings []string        `json:"warnings"`
	Equal    *bool           `json:"equalToFirst,omitempty"`
}

var seen = map[string]bool{}
var corpus []string

func add(doc string) {
	if seen[doc] {
		return
	}
	seen[doc] = true
	corpus = append(corpus, doc)
}

// mutations of one JSON object value, recursively: each key deleted, set to
// null, "", 0, 1.5, true, [], {}, ["x"], its key upper-cased, and its value
// replaced by a string of spaces.
func mutate(v any, set func(any)) {
	m, ok := v.(map[string]any)
	if !ok {
		if arr, isArr := v.([]any); isArr {
			for i := range arr {
				i := i
				orig := arr[i]
				mutate(arr[i], func(nv any) { arr[i] = nv; set(arr); arr[i] = orig })
			}
		}
		return
	}
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		orig := m[k]
		delete(m, k)
		set(m)
		for _, nv := range []any{nil, "", json.Number("0"), json.Number("1.5"), json.Number("70000"), json.Number("3000000000"), true, []any{}, map[string]any{}, []any{"x"}, "  ", json.Number("1e400")} {
			m[k] = nv
			set(m)
		}
		delete(m, k)
		m[strings.ToUpper(k)] = orig
		set(m)
		delete(m, strings.ToUpper(k))
		m[k] = orig
		mutate(orig, func(nv any) { m[k] = nv; set(m); m[k] = orig })
	}
}

func decodeAny(doc string) any {
	dec := json.NewDecoder(strings.NewReader(doc))
	dec.UseNumber()
	var v any
	if err := dec.Decode(&v); err != nil {
		panic(err)
	}
	return v
}

func encode(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	return string(b)
}

func main() {
	out := bufio.NewWriter(os.Stdout)
	defer out.Flush()
	write := func(kind string, v any) {
		b, err := json.Marshal(v)
		if err != nil {
			panic(err)
		}
		fmt.Fprintf(out, "{\"kind\":%q,\"v\":%s}\n", kind, b)
	}

	// ---- definitions
	for _, c := range sourceCases {
		add(definition(c.source, c.split))
		for _, b := range c.bad {
			add(definition(strings.Replace(c.source, b.from, b.to, 1), c.split))
		}
	}
	extra := []string{
		`{"name":"x","target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":"http"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`null`, `{}`, `[]`, `"x"`, `{"name":"x"} {"name":"y"}`, `{"name":"x"}  `, `{"name":"x","source":null,"split":null,"target":null}`,
		`{"name":"x","bogus":1,"source":{"kind":"sqs","region":"eu-west-1","queue":"orders"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":"ftp"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"region":"eu-west-1"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":""},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":5},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":"sqs","region":"eu-west-1","queue":"o","Region":"eu-west-2"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"x","source":{"kind":"sqs","region":"eu-west-1","queue":"o","region":"eu-west-2"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"NAME":"x","Source":{"kind":"sqs","REGION":"eu-west-1","Queue":"o"},"split":{"kind":"none"},"TARGET":` + goodTarget + `}`,
		`{"name":"\u212Aelvin","source":{"kind":"sqs","region":"eu-west-1","queue":"o"},"split":{"kind":"none"},"target":{"\u212Aind":"EVENT","code":"a:b:c:d","batchSize":1,"wrapNonJson":true}}`,
		`{"name":"` + strings.Repeat("é", 101) + `","source":{"kind":"sqs","region":"eu-west-1","queue":"o"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"` + strings.Repeat("e", 200) + `","source":{"kind":"sqs","region":"eu-west-1","queue":"o"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"\u00a0\u2003","source":{"kind":"sqs","region":"eu-west-1","queue":"o"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"\u001c","source":{"kind":"sqs","region":"eu-west-1","queue":"o"},"split":{"kind":"none"},"target":` + goodTarget + `}`,
		`{"name":"orders\n","source":{"kind":"sqs","region":"eu-west-1\n","queue":"o"},"split":{"kind":"none"},"target":{"code":"acme:orders:order:received\n","targetUrl":"https://hooks.example.com/orders","pool":"orders\n","mode":"IMMEDIATE","batchSize":100}}`,
	}
	for _, d := range extra {
		add(d)
	}
	// targets and event targets (event_target_test.go)
	httpBearer := `{"kind":"http","auth":{"kind":"bearer","token":{"name":"orders-token"}}`
	eventTarget := func(extra string) string {
		return `{"kind":"EVENT","code":"acme:orders:order:received","batchSize":100` + extra + `}`
	}
	for _, d := range []string{
		withTarget(httpBearer+`}`, `{"kind":"none"}`, strings.Replace(goodTarget, `{"code"`, `{"kind":"DISPATCH_JOB","code"`, 1)),
		withTarget(httpBearer+`}`, `{"kind":"none"}`, strings.Replace(goodTarget, `"batchSize":100`, `"batchSize":100,"dataOnly":true`, 1)),
		withTarget(httpBearer+`}`, `{"kind":"none"}`, strings.Replace(goodTarget, `"batchSize":100`, `"batchSize":100,"wrapNonJson":true`, 1)),
		withTarget(httpBearer+`}`, `{"kind":"none"}`, strings.Replace(goodTarget, `{"code"`, `{"kind":"QUEUE","code"`, 1)),
		withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"none"}`, eventTarget(`,"wrapNonJson":true`)),
		withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"json","arrayPath":"$"}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"body":"JSON"}}`, `{"kind":"none"}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"contentTypes":["application/json"],"body":"JSON_OBJECT"}}`, `{"kind":"none"}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"body":"XML"}}`, `{"kind":"none"}`, eventTarget(`,"wrapNonJson":true`)),
		withTarget(httpBearer+`}`, `{"kind":"none"}`, eventTarget(`,"wrapNonJson":true`)),
		withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"none"}`, eventTarget(``)),
		withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"csv","header":true}`, eventTarget(``)),
		withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"xml","element":"row"}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"body":"NONE"}}`, `{"kind":"none"}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"body":"JSON"}}`, `{"kind":"csv","header":false}`, eventTarget(``)),
		withTarget(httpBearer+`,"accept":{"contentTypes":["text/plain"]}}`, `{"kind":"none"}`, eventTarget(`,"wrapNonJson":false`)),
		withTarget(httpBearer+`,"accept":{"body":"JSON"}}`, `{"kind":"none"}`, `{"kind":"EVENT","code":"orders","batchSize":0}`),
		withTarget(httpBearer+`,"accept":{"body":"JSON"}}`, `{"kind":"none"}`, eventTarget(`,"targetUrl":"https://h.example.com/o","pool":"p","connection":"c","serviceAccount":"s","mode":"IMMEDIATE","dataOnly":true`)),
		definition(httpBearer+`,"accept":{}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"contentTypes":[],"body":"NONE"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"contentTypes":["application/xml","text/xml","application/vnd.api+json","Application/JSON"],"body":"XML"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"body":"YAML"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"body":"json"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"contentTypes":["xml","application/","/json","application/json; charset=utf-8","text/*","a b/c"]}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"contentTypes":["text/xml","nope",null]}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"contentType":["a/b"]}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"body":"NONE"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"accept":{"body":"XML"}}`, `{"kind":"none"}`),
		definition(httpBearer+`,"auth":null}`, `{"kind":"none"}`),
	} {
		add(d)
	}
	// rate limits
	for _, rl := range []string{`{"requests":1,"per":"PT0.001S"}`, `{"requests":1000,"per":"PT0.001S"}`, `{"requests":1001,"per":"PT0.001S"}`, `{"requests":1000000,"per":"P1D"}`, `{"requests":1000001,"per":"P1D"}`, `{"requests":0,"per":"PT0S"}`, `{"requests":-1,"per":"PT1S"}`, `{"requests":1,"per":"P1DT1S"}`, `null`} {
		add(definition(`{"kind":"http","auth":{"kind":"bearer","token":{"name":"t"}},"rateLimit":`+rl+`}`, `{"kind":"none"}`))
	}
	// the source guard at save (hardening_test.go)
	apiPoll := func(url, auth string) string {
		return `{"kind":"api-poll","url":"` + url + `","method":"GET","auth":` + auth + `,"results":{"kind":"json-path","path":"$"},"every":"PT1M","idleDelay":"PT5M"}`
	}
	dbPoll := func(jdbc string) string {
		return `{"kind":"database-poll","jdbcUrl":"` + strings.ReplaceAll(jdbc, `\`, `\\`) + `","username":"u","password":{"name":"pw"},"table":"orders","track":{"kind":"watermark","column":"id","type":"NUMBER"},"maxRows":100,"every":"PT1M"}`
	}
	sftpAt := func(host string) string {
		return `{"kind":"sftp","host":"` + host + `","port":22,"directory":"/in","username":"u","credential":{"name":"pw"},"every":"PT5M"}`
	}
	for _, h := range hosts() {
		if !strings.ContainsAny(h, `"\`) {
			add(definition(sftpAt(h), `{"kind":"none"}`))
		}
	}
	for _, u := range urls() {
		if strings.ContainsAny(u, `"\`) {
			continue
		}
		add(definition(apiPoll(u, `{"kind":"none"}`), `{"kind":"json","arrayPath":"$"}`))
		add(definition(apiPoll(`https://api.example.com/x`, `{"kind":"oauth-client-credentials","tokenUrl":"`+u+`","clientId":"c","clientSecret":{"name":"s"},"credentialsIn":"BODY"}`), `{"kind":"json","arrayPath":"$"}`))
		add(definition(`{"kind":"rabbitmq","uri":"`+u+`","queue":"q","username":"u","password":{"name":"pw"}}`, `{"kind":"none"}`))
		add(definition(`{"kind":"custom","type":"mix","settings":{"endpoint":"`+u+`","account":"x"}}`, `{"kind":"none"}`))
		add(withTarget(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`, `{"kind":"none"}`, `{"code":"acme:orders:order:received","targetUrl":"`+u+`","pool":"orders","mode":"IMMEDIATE","batchSize":100}`))
	}
	for _, j := range jdbcURLs() {
		add(definition(dbPoll(j), `{"kind":"none"}`))
	}
	add(definition(`{"kind":"custom","type":"mix","settings":{"endpoints":["http://localhost:9000/feed","https://ok.example.com"],"account":"x"}}`, `{"kind":"none"}`))
	add(definition(`{"kind":"custom","type":"mix","settings":{"n":1,"m":1.0,"big":12345678901234567890,"tiny":0.0000001,"huge":1e21,"neg":-0,"exp":1E2,"list":[],"nested":{"a":1},"nil":null}}`, `{"kind":"none"}`))
	add(definition(`{"kind":"custom","type":"mix","settings":{}}`, `{"kind":"none"}`))
	add(definition(`{"kind":"custom","type":"mix","settings":null}`, `{"kind":"none"}`))
	add(definition(`{"kind":"custom","type":"mix"}`, `{"kind":"none"}`))
	add(definition(`{"kind":"custom","type":"mix","settings":{"9a":"x","a_b":"y","kind":"z"}}`, `{"kind":"none"}`))
	// sftp host keys
	add(definition(`{"kind":"sftp","host":"sftp.example.com","port":22,"directory":"/in","username":"u","credential":{"name":"pw"},"every":"PT5M","knownHosts":"sftp.example.com ssh-ed25519 AAAA"}`, `{"kind":"none"}`))
	add(definition(`{"kind":"sftp","host":"sftp.example.com","port":22,"directory":"/in","username":"u","credential":{"name":"pw"},"every":"PT5M","acceptAnyHostKey":true}`, `{"kind":"none"}`))
	add(definition(`{"kind":"sftp","host":"sftp.example.com","port":22,"directory":"/in","username":"u","credential":{"name":"pw"},"every":"PT5M","knownHosts":"h k","acceptAnyHostKey":true}`, `{"kind":"none"}`))
	add(definition(`{"kind":"sftp","host":"sftp.example.com","port":22,"directory":"/in","username":"u","credential":{"name":"pw"},"every":"PT5M","knownHosts":null,"acceptAnyHostKey":false}`, `{"kind":"none"}`))
	// config references (config_test.go)
	withoutURL := func(source string) string {
		return `{"name":"Orders","source":` + source + `,"split":{"kind":"none"},"target":{"code":"acme:orders:order:received","pool":"orders","mode":"IMMEDIATE","batchSize":100}}`
	}
	for _, s := range []string{
		`{"kind":"sftp","config":"mix-positions"}`, `{"kind":"api-poll","config":true}`,
		`{"kind":"custom","type":"acme-orders","config":"shared"}`, `{"kind":"custom","type":"acme-orders","config":true}`,
		`{"kind":"http","config":"k"}`, `{"kind":"sqs","config":"k"}`, `{"kind":"rabbitmq","config":"k"}`, `{"kind":"s3","config":"k"}`, `{"kind":"database-poll","config":"k"}`,
		`{"kind":"custom","type":"acme","config":"k"}`,
		`{"kind":"sftp","config":"k","host":"sftp.example.com","port":22}`,
		`{"kind":"custom","type":"acme","config":"k","settings":{"a":"b"}}`,
		`{"kind":"sqs","config":"mix-positions"}`, `{"kind":"sqs","config":"a"}`, `{"kind":"sqs","config":"9lives"}`, `{"kind":"sqs","config":"Mix"}`,
		`{"kind":"sqs","config":"-x"}`, `{"kind":"sqs","config":"x-"}`, `{"kind":"sqs","config":"a_b"}`, `{"kind":"sqs","config":""}`,
		`{"kind":"sqs","config":"` + strings.Repeat("a", 65) + `"}`, `{"kind":"sqs","config":"` + strings.Repeat("a", 64) + `"}`,
		`{"kind":"sqs","config":false}`, `{"kind":"sqs","config":null}`, `{"kind":"sqs","config":5}`, `{"kind":"sqs","config":["k"]}`, `{"kind":"sqs","config":{"a":1}}`,
		`{"kind":"mix","config":"k"}`, `{"kind":"","config":"k"}`, `{"config":"k"}`, `{"kind":7,"config":"k"}`,
		`{"kind":"custom","config":"k"}`, `{"kind":"custom","type":"Bad Type","config":"k"}`, `{"kind":"custom","type":"sftp","config":"k"}`,
		`{"kind":"custom","type":5,"config":"k"}`, `{"kind":"sqs","type":"x","config":"k"}`, `{"kind":"sqs","config":"k","Config":"j"}`,
	} {
		add(withoutURL(s))
	}
	add(strings.Replace(withoutURL(`{"kind":"sqs","region":"eu-west-1","queue":"q"}`), `"pool"`, `"targetUrl":"","pool"`, 1))
	add(strings.Replace(withoutURL(`{"kind":"sqs","config":"k"}`), `"pool"`, `"targetUrl":"ftp://x","pool"`, 1))
	add(withTarget(`{"kind":"sqs","config":"orders"}`, `{"kind":"none"}`, eventTarget(`,"wrapNonJson":true`)))

	// mechanical mutations of the good cases
	var bases []string
	for _, c := range sourceCases {
		bases = append(bases, definition(c.source, c.split))
	}
	bases = append(bases, withTarget(httpBearer+`,"accept":{"contentTypes":["application/json"],"body":"JSON_OBJECT"}}`, `{"kind":"none"}`, eventTarget(``)))
	bases = append(bases, withoutURL(`{"kind":"custom","type":"acme-orders","config":"shared"}`))
	for _, b := range bases {
		root := decodeAny(b)
		mutate(root, func(v any) { add(encode(v)) })
	}

	first := map[string]ing.Definition{}
	_ = first
	for _, doc := range corpus {
		v := defVector{In: doc, Problems: []problem{}, Warnings: []string{}}
		d, err := ing.ParseDefinition([]byte(doc))
		if err != nil {
			v.Err = err.Error()
		} else {
			v.OK = true
			raw, merr := json.Marshal(d)
			if merr != nil {
				v.Err = "marshal: " + merr.Error()
				v.OK = false
			} else {
				v.JSON = string(raw)
				for _, p := range d.Validate() {
					v.Problems = append(v.Problems, problem{p.Field, p.Code, p.Message})
				}
				v.Warnings = append(v.Warnings, d.Warnings()...)
				// The marshalled form parses back to a definition that is Equal.
				back, berr := ing.ParseDefinition(raw)
				eq := berr == nil && back.Equal(d)
				v.Equal = &eq
			}
		}
		write("definition", v)
	}

	// ---- hosts
	for _, h := range hosts() {
		err := ing.CheckSourceHost(h)
		msg := ""
		if err != nil {
			msg = err.Error()
		}
		write("host", map[string]any{"in": h, "err": msg})
	}

	// ---- urls
	for _, u := range urls() {
		p, err := url.Parse(u)
		if err != nil {
			write("url", map[string]any{"in": u, "ok": false})
			continue
		}
		write("url", map[string]any{"in": u, "ok": true, "scheme": p.Scheme, "user": p.User != nil, "host": p.Host,
			"hostname": p.Hostname(), "fragment": p.Fragment, "escapedPath": p.EscapedPath(), "opaque": p.Opaque})
	}

	// ---- ip addresses
	for _, a := range hosts() {
		ip, err := netip.ParseAddr(a)
		if err != nil {
			write("ip", map[string]any{"in": a, "ok": false})
			continue
		}
		u := ip.Unmap()
		write("ip", map[string]any{"in": a, "ok": true, "string": ip.String(), "unmapped": u.String(),
			"unspecified": u.IsUnspecified(), "multicast": u.IsMulticast(), "linkLocal": u.IsLinkLocalUnicast(),
			"loopback": u.IsLoopback(), "private": u.IsPrivate(), "global": u.IsGlobalUnicast()})
	}

	// ---- durations
	for _, s := range []string{"PT10S", "PT5M", "PT1H", "PT1H30M", "P1D", "P1DT2H", "PT0.5S", "pt30s", "PT0.001S", "", "P", "PT", "P1DT", "10S",
		"PT-5S", "PT5", "1H", "PT1.S", "PT5M1H", "PT0S", "P0D", "PT0.000000001S", "PT1.1234567891S", "P106751D", "P106752D", "PT9223372036S",
		"P53375DT23H", "P50000DT2562047H", "P1DT24H60M60S", "pt1h0.25s", "P1d", "PT1H\n", " PT1S", "PT1,5S", "PT٣S", "P2D", "PT24H", "PT86400S", "PT86400.000000001S"} {
		d, err := ing.ParseDuration(s)
		if err != nil {
			write("duration", map[string]any{"in": s, "ok": false, "err": err.Error()})
			continue
		}
		write("duration", map[string]any{"in": s, "ok": true, "nanos": int64(d), "string": ing.Duration(d).String()})
	}
	for _, n := range []int64{0, 1, 999, 1_000_000, 1_500_000_000, int64(time.Hour + 250*time.Millisecond), int64(26 * time.Hour), int64(59*time.Second + 999999999), int64(time.Minute + time.Nanosecond), -1, -int64(time.Hour), math.MaxInt64} {
		write("durationString", map[string]any{"nanos": n, "string": ing.Duration(time.Duration(n)).String()})
	}

	// ---- floats as encoding/json writes them
	for _, f := range []float64{0, 1, -1, 1.5, 0.1, 100, 1e20, 1e21, 1.5e21, 123456789012345678, 12345678901234567890, 1e-6, 1e-7, 1.5e-7, 0.000001234, -0.0, 3.0000000000000004, 1e100, 2.5e-300, math.MaxFloat64, math.SmallestNonzeroFloat64, 9007199254740993} {
		b, _ := json.Marshal(f)
		write("float", map[string]any{"bits": math.Float64bits(f), "text": string(b)})
	}
}

func hosts() []string {
	return []string{
		"127.0.0.1", "127.1.2.3", "::1", "[::1]", "localhost", "LOCALHOST", "db.localhost", "localhost.",
		"169.254.169.254", "169.254.170.2", "fe80::1", "fe80::1%eth0", "0.0.0.0", "::", "224.0.0.1",
		"fd00:ec2::254", "100.100.100.200", "::ffff:127.0.0.1", "::ffff:169.254.169.254",
		"metadata.google.internal", "metadata", "Metadata.Google.Internal.", "instance-data", "metadata.goog",
		"2130706433", "0x7f000001", "0x7f.1", "127.1", "017700000001",
		"10.1.2.3", "192.168.1.20", "172.16.0.9", "fd12:3456::1", "100.64.0.1",
		"sftp.example.com", "db-1.internal", "orders.corp", "1st-db.example.com", "8.8.8.8",
		"", " ", "  localhost  ", "[fe80::1]", "[", "]", "[]", "::%eth0", "::1%eth0", "fe80::1%", "%eth0", "1.2.3.4%eth0",
		"010.1.1.1", "192.168.01.1", "256.1.1.1", "1.2.3", "1.2.3.4.5", "1..2.3", ".1.2.3", "1.2.3.", "0x", "0X7F.1", "0xg.1",
		"a..b", "a.", ".", "..", "-1.2.3.4", "1.2.3.-4", "255.255.255.255", "ff02::1", "ff01::1", "fec0::1", "fc00::1", "fe80::",
		"febf::1", "fec0::", "::ffff:100.100.100.200", "::ffff:0:0", "::ffff:0.0.0.0", "64:ff9b::1.2.3.4", "2001:db8::1", "2001:0db8:0000:0000:0000:0000:0000:0001",
		"2001:db8:0:0:1:0:0:1", "2001:db8::1:0:0:1", "0:0:0:0:0:0:0:1", "1:2:3:4:5:6:7:8", "1:2:3:4:5:6:7:8:9", "1::2::3", ":1", "1:", "::1.2.3.4", "1::1.2.3.4",
		"1:2:3:4:5:6:1.2.3.4", "1:2:3:4:5:6:7:1.2.3.4", "12345::1", "fffff::1", "::ffff:127.0.0.1%x", "FE80::ABCD", "metadata.azure.internal", "METADATA.TENCENTYUN.COM",
		"metadata.platformequinix.com", "instance-data.ec2.internal", "x.metadata.google.internal", "localhost.localdomain", "my.localhost.", "LocalHost..", "1e100.net",
		"100.100.100.201", "fd00:ec2::255", "fd00:ec2:0::254", "fd00:EC2::254%eth0", "169.253.255.255", "169.255.0.0", "223.255.255.255", "239.255.255.255", "240.0.0.0",
		"127.0.0.1.", "[::1]:22", "::ffff:7f00:1", "0.0.0.0.", "00", "0", "1", "4294967295", "0x0", "0xffffffff", "08", "1.2.3.4 ", "١٢٧.0.0.1", "ｌocalhost", "café.example.com",
	}
}

func urls() []string {
	return []string{
		"https://api.example.com/v1/orders?limit=100", "ftp://api.example.com/v1", "https://u:p@api.example.com/v1", "https://api.example.com/a/../b",
		"https://api.example.com/a/./b", "https://api.example.com//b", "https://api.example.com", "https://api.example.com/", "http://169.254.169.254/latest/meta-data",
		"http://[::1]/token", "http://[::1]:8080/token", "http://[fe80::1%25eth0]/x", "http://[fe80::1%eth0]/x", "http://[1.2.3.4]/x", "http://[::ffff:1.2.3.4]/x",
		"http://a:1:2/x", "amqp://a:1:2/x", "amqp://localhost:5672", "amqps://mq.example.com", "amqps://feed:pw@mq.example.com", "amqp://", "amqp:", "amqp:/x",
		"https://api.example.com/x#frag", "https://api.example.com/x#", "https://api.example.com/x?a#b", "https://api.example.com/x%2Fy", "https://api.example.com/x%zz",
		"https://api.example.com/x%41", "https://api.example.com/ü", "https://api.example.com/a b", "https://api.example.com/a%20b", "https://api.example.com/[x]",
		"https://api.example.com/a?", "https://exa mple.com/", "https://exa%20mple.com/", "https://ex%41mple.com/", "https://éxample.com/", "https://ex<a>mple.com/",
		"https://user@example.com/", "https://@example.com/", "https://us er@example.com/", "https://u%zz@example.com/", "https://u@p@example.com/", "HTTPS://Example.COM/X",
		"https:example.com", "https:/example.com", "https:///example.com", "//example.com/x", "example.com/x", "/x", "", "http://", "http://:80", "http://:80/x",
		"http://example.com:abc/", "http://example.com:/", "http://example.com:80:90/", "http://[::1", "http://::1]/", "http://a[b]/", "http://\x01/", "http://exa\tmple.com",
		"1http://x.example", "+http://x.example", "h+t.t-p://x.example/", ":foo", "mailto:a@b.c", "http://localhost:9000/feed", "http://LOCALHOST/", "http://127.0.0.1:5432",
		"http://2130706433/", "http://0x7f.1/", "http://metadata.google.internal/computeMetadata/v1/", "https://api.example.com/x;y=1", "https://api.example.com/~a/!$&'()*+,;=:@-",
		"https://api.example.com/%2e%2e/b", "https://api.example.com/a/..", "https://api.example.com/..", "https://api.example.com/.hidden", "https://api.example.com/a..b",
		"https://h.example.com/o", "https://hooks.example.com/orders", "http://x", "ws://x.example/", "http://[fd00:ec2::254]/", "http://[::]/", "http://0.0.0.0/",
		"http://[fe80::1%25en0]:8080/x", "http://[fe80::1%25%65n0]/", "http://[fe80::1%25en%0a0]/", "http://x.example/a%2", "http://x.example/#%zz", "http://x.example/#a b",
	}
}

func jdbcURLs() []string {
	return []string{
		"jdbc:postgresql://127.0.0.1:5432/orders", "jdbc:postgresql://db1.example.com:5432,169.254.169.254:5432/orders", "jdbc:h2:mem:orders", "jdbc:sqlite:/etc/passwd",
		"jdbc:oracle:thin:@ORDERS", "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=localhost)(PORT=1521)))", "jdbc:sqlserver://;serverName=127.0.0.1;databaseName=orders",
		"jdbc:mysql://address=(protocol=tcp)(host=localhost)(port=3306)/orders", "jdbc:postgresql://db.example.com/orders?socketFactory=org.springframework.context.support.ClassPathXmlApplicationContext",
		"jdbc:mysql://db.example.com/orders?allowLoadLocalInfile=true", "jdbc:postgresql://10.0.0.5:5432/orders", "jdbc:postgresql://db1.example.com,db2.example.com:5433/orders?ssl=true",
		`jdbc:sqlserver://sql.corp\INST01:1433;databaseName=orders`, "jdbc:oracle:thin:@//ora.corp:1521/ORDERS", "jdbc:oracle:thin:@ora.corp:1521:ORDERS", "jdbc:mysql://[fd12::5]:3306/orders",
		"jdbc:postgresql://user@db.example.com/x", "jdbc:postgresql://u:p@localhost/x", "jdbc:postgresql:///x", "jdbc:postgresql://", "jdbc:postgresql://?host=localhost",
		"jdbc:postgresql://db.example.com/x?host=127.0.0.1", "jdbc:postgresql://db.example.com/x?SslFactory=x", "jdbc:postgresql://db.example.com/x?sslfactory =x",
		"jdbc:postgresql://db.example.com/x?a=1&loggerFile=/tmp/x", "jdbc:h2:tcp://db.example.com/x;INIT=RUNSCRIPT FROM 'x'", "jdbc:h2:tcp://localhost/x",
		"jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=ora1.corp))(ADDRESS=(HOST=127.0.0.1)))", "jdbc:oracle:thin:@", "jdbc:oracle:thin:@ora.corp", "jdbc:ORACLE:thin:@//[::1]:1521/x",
		"jdbc:mysql://[fd12::5", "jdbc:mysql://[]:3306/x", "jdbc:postgresql://, ,db.example.com/x", "jdbc:postgresql://db.example.com;serverName=metadata/x",
		"jdbc:sqlserver://;server=localhost", "jdbc:postgresql://db.example.com/x?autoDeserialize=true", "jdbc:mysql://db.example.com/x?queryInterceptors=x",
		"jdbc:postgresql://db.example.com/x?(init=1", "jdbc:postgresql://db.example.com/x?init.x=1", "postgresql://db.example.com/x", "jdbc:", "jdbc://localhost/x",
		"jdbc:postgresql://db.example.com:5432/x?ssl=true;HOST=127.0.0.1", "jdbc:postgresql://LOCALHOST/x", "jdbc:postgresql://0x7f.1/x", "jdbc:postgresql://db.example.com/x\\y",
	}
}
