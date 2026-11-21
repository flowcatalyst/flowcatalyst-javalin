package main

// Differential vectors for the Java port of the definition file (file.go):
// Go's own answers for ParseFiles (the files, as their JSON form, or the
// error), File.YAML for each file read, and File.YAML for every definition the
// model vectors record as parsing. The corpus is the Go tests' files, YAML
// edge cases put into each kind of field, and the shapes a file can take.

import (
	"bufio"
	"compress/gzip"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"unicode/utf8"

	ing "ingvec/ing"
)

const sftpFile = `application: ingest
client: acme
code: orders-sftp
name: Orders over SFTP
active: true
source:
  kind: sftp
  host: sftp.example.com
  port: 22
  directory: /in/orders
  username: feed
  credential:
    name: sftp-password
  include: '*.csv'
  every: PT5M
split:
  kind: csv
  header: true
target:
  code: acme:orders:order:received
  targetUrl: https://hooks.example.com/orders
  pool: orders
  connection: orders-conn
  mode: NEXT_ON_ERROR
  batchSize: 100
`

const eventFile = `application: ingest
client: acme
code: orders-push
name: Orders pushed
source:
  kind: http
  auth:
    kind: bearer
    token:
      name: orders-token
  accept:
    contentTypes:
      - application/json
    body: JSON_OBJECT
split:
  kind: none
target:
  kind: EVENT
  code: acme:orders:order:received
  batchSize: 100
`

const dataOnlyFile = `application: ingest
client: acme
code: orders-raw
name: Orders raw
source:
  kind: http
  auth:
    kind: bearer
    token:
      name: orders-token
  accept:
    contentTypes:
      - application/xml
      - text/xml
    body: XML
split:
  kind: none
target:
  kind: DISPATCH_JOB
  code: acme:orders:order:received
  targetUrl: https://hooks.example.com/orders
  pool: orders
  mode: IMMEDIATE
  batchSize: 100
  dataOnly: true
`

const flatRefFile = `application: ingest
client: acme
code: mix-feed
name: Mix feed
active: true
source:
  kind: mix
  config: mix-positions
split:
  kind: none
target:
  code: acme:orders:order:received
  pool: orders
  mode: IMMEDIATE
  batchSize: 100
`

const ownRefFile = `application: ingest
client: acme
code: orders
name: Orders
active: true
source:
  kind: api-poll
  config: true
split:
  kind: json
  arrayPath: $.items
target:
  code: acme:orders:order:received
  targetUrl: https://hooks.example.com/orders
  pool: orders
  mode: IMMEDIATE
  batchSize: 100
`

const besideConfigFile = `application: ingest
client: acme
code: x
name: X
source:
  kind: mix
  config: k
  interval: PT5M
split: {kind: none}
target: {code: "acme:a:b:c", pool: p, mode: IMMEDIATE, batchSize: 1}
`

const kindCustomFile = `application: ingest
client: acme
code: mix
name: Mix
source:
  kind: custom
  type: mix
  settings:
    apiUrl: https://api.mix.example
split:
  kind: none
target:
  code: a:b:c:d
  targetUrl: https://x.example.com
  pool: p
  mode: IMMEDIATE
  batchSize: 1
`

const heartbeatFile = `application: ingest
clients: [acme, globex]
code: heartbeat
source:
  kind: camel-route
  yaml: "from: {uri: 'timer:x'}"
split:
  kind: json
target:
  code: acme:feed:beat:received
  targetUrl: https://hooks.example.com/beat
  pool: orders
`

// customFile is a flat extension source whose one setting holds the value.
func customFile(value string) string {
	return "application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  kind: mix\n  v: " + value +
		"\nsplit:\n  kind: none\ntarget:\n  code: a:b:c:d\n  targetUrl: https://x.example.com\n  pool: p\n  mode: IMMEDIATE\n  batchSize: 1\n"
}

// scalars are YAML scalars as they may be written in a file.
var scalars = []string{
	"yes", "no", "on", "off", "y", "n", "Y", "N", "Yes", "NO", "On", "OFF", "true", "True", "TRUE", "false", "False", "FALSE", "tRUE",
	"0777", "0o17", "0O17", "-0o17", "0x1F", "0X1f", "-0x1F", "0b101", "0B101", "-0b11", "+12", "-12", "1_000", "1__0", "_1", "1_", "0x_1F", "0b_1",
	"1:30", "190:20:30", "-1:30", "12e3", "12E3", "1.0", "1.", ".5", "+.5", "-.5", "1e400", "-1e400", "1e-400", "0.1", "3.14", "1e5", "1E+05", "1e+21",
	"1.5e300", "0.0", "-0.0", "-0", "+0", "00", "007", "08", "0.5e", "1e", "e5", ".e5", "._5", "5_.0", "1.0_0",
	".inf", ".Inf", ".INF", "+.inf", "-.inf", "-.Inf", ".nan", ".NaN", ".NAN", "inf", "nan", "Infinity", "0x1p-2",
	"~", "null", "Null", "NULL", "nULL", "",
	"2001-12-14", "2001-12-14t21:59:43.10-05:00", "2001-12-14T21:59:43.10Z", "2001-12-14 21:59:43.10", "2001-12-14 21:59:43.10 -5", "2002-2-3", "2001-13-45", "20011-12-14",
	"2001-12-14T21:59:43+02:00", "1999-12-31T23:59:59.123456789Z", "2001-02-29", "2000-02-29",
	`"123"`, `'true'`, `"null"`, `''`, `""`, `"\u00e9"`, `"\x41"`, `"\t"`, `"a\nb"`, `'it''s'`, `"say \"hi\""`, `"\/"`, `"\N\_\L\P"`, `"\U0001F600"`,
	"!!str 123", "!!str true", "!!int \"42\"", "!!int 42", "!!int abc", "!!int 1.5", "!!float 1", "!!float \"2\"", "!!float abc", "!!bool yes", "!!bool true",
	"!!null ''", "!!null x", "!!binary aGVsbG8=", "!!binary '!!!'", "!!timestamp 2001-12-14", "!!timestamp abc", "!foo bar", "! 12", "! true", "!!map x",
	"!<tag:yaml.org,2002:int> 5", "!<tag:yaml.org,2002:str> 5",
	"9223372036854775807", "9223372036854775808", "18446744073709551615", "18446744073709551616", "-9223372036854775808", "-9223372036854775809",
	"0x7FFFFFFFFFFFFFFF", "0x8000000000000000", "0xFFFFFFFFFFFFFFFF", "0x10000000000000000",
	"12abc", "abc", "a b", "-", "--", "- x", "a: b", "a:b", "a #c", "x#y", "'*.csv'", "*.csv", "&a 5", "@x", "`x", "%x", "<<", "=", "?", "? x", "|", ">", "{a: 1}", "[1, 2]", "[]", "{}",
	"|\n    literal\n", "|-\n    stripped\n", "|+\n    kept\n\n", ">\n    folded\n    text\n", ">-\n    a\n\n    b\n", "|2\n      indented\n",
	"é", "\"\\ufeff\"", "日本", "a\tb", "\"\\u0085\"", "\"\\u2028\"", "\"\\x01\"", "\"\\x7f\"",
	"&anchor value", "[a, &x b, *x]", "{a: &y 1, b: *y}",
}

func duplicateCases() []string {
	return []string{
		sftpFile + "name: Again\n",
		strings.Replace(sftpFile, "  port: 22\n", "  port: 22\n  port: 23\n", 1),
		strings.Replace(sftpFile, "  port: 22\n", "  port: 22\n  Port: 23\n", 1),
		customFile("1") + "",
		strings.Replace(customFile("{a: 1, a: 2}"), "", "", 1),
		strings.Replace(customFile(`{"1": a, 1: b}`), "", "", 1),
		strings.Replace(customFile(`{1: a, 1: b}`), "", "", 1),
		strings.Replace(customFile(`{? [a]: 1, ? [b]: 2}`), "", "", 1),
		strings.Replace(customFile(`{*x: 1}`), "", "", 1),
	}
}

func structuralCases() []string {
	base := strings.Replace(sftpFile, "active: true\n", "", 1)
	return []string{
		// anchors, aliases and merge keys
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: &s\n  kind: csv\n  header: true\n", 1) + "---\n" + base,
		"x: &t\n  code: acme:orders:order:received\n" + base,
		strings.Replace(base, "target:\n", "target:\n  <<: {pool: other}\n", 1),
		strings.Replace(base, "target:\n", "target:\n  <<: [{pool: other}, {mode: IMMEDIATE}]\n", 1),
		strings.Replace(base, "target:\n", "target:\n  <<: {zzz: 1}\n", 1),
		strings.Replace(base, "target:\n", "target:\n  <<: 5\n", 1),
		strings.Replace(base, "target:\n", "target:\n  <<: [5]\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: &s\n  kind: csv\n  header: true\n", 1) +
			strings.Replace(strings.Replace(base, "application: ingest\n", "", 1), "split:\n  kind: csv\n  header: true\n", "", 1),
		"base: &b\n  kind: csv\n  header: true\n" + strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split:\n  <<: *b\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: &s\n  kind: csv\n  header: true\nsplit2: *s\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: *nope\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: &s\n  kind: csv\n  header: *s\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: &n Orders over SFTP\n", 1) + "---\n" + strings.Replace(base, "name: Orders over SFTP\n", "name: *n\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: &n Orders over SFTP\ncode: *n\n", 1),
		"&doc\n" + base,
		// documents
		"", "---\n", "--- \n...\n", "# only a comment\n", "---\n---\n" + base, base + "...\n", base + "...\n---\n" + base, base + "---\n",
		"%YAML 1.2\n---\n" + base, "%YAML 1.1\n---\n" + base, "%YAML 2.0\n---\n" + base, "%TAG !e! tag:example.com,2000:\n---\n" + base,
		"--- " + strings.Replace(base, "\n", "\n", 1), "~\n", "null\n", "- a\n- b\n", "plain text\n", "5\n", "{}\n", "[]\n", "---\n{}\n---\n[]\n",
		strings.ReplaceAll(base, "\n", "\r\n"), "\ufeff" + base, base + "\x00", "a: \xff\n",
		// indentation and tabs
		strings.Replace(base, "  kind: sftp\n", "\tkind: sftp\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind:\tsftp\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind: sftp\t\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind: sftp # comment\n", 1),
		strings.Replace(base, "  kind: sftp\n", "   kind: sftp\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split:\n    kind: csv\n    header: true\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: {kind: csv, header: true}\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: {kind: csv, header: true,}\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: {kind: csv, header: true\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: {\"kind\": \"csv\", \"header\": true}\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "\"split\": {\"kind\":\"csv\",\"header\":true}\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "? split\n: kind: csv\n  header: true\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split:\n- kind\n", 1),
		strings.Replace(base, "split:\n  kind: csv\n  header: true\n", "split: |\n  kind: csv\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: Orders\n  over SFTP\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: 'Orders\n\n  over SFTP'\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: \"Orders \\\n  over SFTP\"\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: >\n  Orders\n  over\n\n  SFTP\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: |\n  Orders\n   over\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: Orders: over SFTP\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: Orders over SFTP #c\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: [Orders]\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name: {a: b}\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "name:\n", 1),
		strings.Replace(base, "name: Orders over SFTP\n", "", 1),
		strings.Replace(base, "application: ingest\n", "application: 5\n", 1),
		strings.Replace(base, "application: ingest\n", "application: [a]\n", 1),
		strings.Replace(base, "application: ingest\n", "application:\n", 1),
		strings.Replace(base, "application: ingest\n", "Application: ingest\n", 1),
		strings.Replace(base, "code: orders-sftp\n", "code: 123\n", 1),
		strings.Replace(base, "code: orders-sftp\n", "code: true\n", 1),
		strings.Replace(base, "client: acme\n", "client: ~\n", 1),
		strings.Replace(base, "client: acme\n", "client: 0x10\n", 1),
		// active
		base + "active: yes\n", base + "active: true\n", base + "active: false\n", base + "active: ~\n", base + "active: 1\n", base + "active: 'true'\n",
		base + "keepFailedPayloads: true\n", base + "keepFailedPayloads: false\n", base + "keepFailedPayloads: on\n",
		// sources that are not maps, kinds that are not text
		strings.Replace(base, "source:\n  kind: sftp\n", "source: sftp\nx:\n  kind: sftp\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind: 5\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind: ~\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  kind: SFTP\n", 1),
		strings.Replace(base, "  kind: sftp\n", "  Kind: sftp\n", 1),
		strings.Replace(base, "  kind: sftp\n", "", 1),
		strings.Replace(base, "source:\n", "source: []\nx:\n", 1),
		// flat extension sources
		customFile("x"), customFile("x") + "", strings.Replace(customFile("x"), "  kind: mix\n", "  kind: mix\n  settings: {a: 1}\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n", "  kind: mix\n  type: other\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n", "  kind: mix\n  config: k\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n", "  kind: mix\n  config: true\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n", "  kind: Mix Feed\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n  v: x\n", "  kind: custom\n  type: mix\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n  v: x\n", "  kind: custom\n  type: mix\n  settings: {v: x}\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n  v: x\n", "  kind: custom\n  type: mix\n  v: x\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n  v: x\n", "  kind: custom\n  type: mix\n  config: k\n", 1),
		strings.Replace(customFile("x"), "  kind: mix\n  v: x\n", "  kind: mix\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  v: [1, 2.5, 'x', true, null, {a: [b]}, []]\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  a: 1\n  b: 2\n  c: 3\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  1: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  true: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  null: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  ~: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  ? [a]\n  : x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  v: {1: x}\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  \"1\": x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  !!str 1: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  2001-12-14: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  1.5: x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  é: x\n  b: x\n  B: x\n  _: x\n  \"\": x\n  \"\\U0001F600\": x\n  \"\\uFFFD\": x\n", 1),
		strings.Replace(customFile("x"), "  v: x\n", "  b: 1\n  B: 2\n", 1),
		// clients
		strings.Replace(sftpFile, "client: acme\n", "clients:\n  - acme\n  - clt_0ABCDEFGHJKMN\n  - Globex\n", 1),
		heartbeatFile,
		sftpFile + "---\n" + strings.Replace(strings.Replace(sftpFile, "client: acme\n", "clients: [acme, globex]\n", 1), "orders-sftp", "orders-two", 1),
		strings.Replace(sftpFile, "client: acme\n", "client: acme\nclients: [globex]\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: []\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: acme\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, '']\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, '  ']\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, {a: 1}]\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, 5]\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, ~]\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, ACME]\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, ' acme ']\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, '*']\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [acme, ' * ']\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "client: acme\nclients: '*'\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: all\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: \"*\"\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: ' *'\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: ~\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: {a: 1}\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "client: '*'\n", 1),
		strings.Replace(sftpFile, "client: acme\n", "clients: [' Acme', é, 'x\ty']\n", 1),
		strings.Replace(strings.Replace(customFile("x"), "client: acme\n", "clients: [a, b]\n", 1), "  v: x\n", "  config: k\n", 1),
		strings.Replace(base, "split:\n", "clients: [a]\nsplit:\n", 1),
	}
}

type fileVector struct {
	In    string            `json:"in"`
	Bytes string            `json:"inBase64,omitempty"` // the input, when it is not valid UTF-8
	OK    bool              `json:"ok"`
	Err   string            `json:"err,omitempty"`
	Files []json.RawMessage `json:"files"`
	YAML  []string          `json:"yaml"`
}

type writeVector struct {
	Definition string `json:"definition"`
	Active     string `json:"active"` // "true", "false" or "" (unsaid)
	YAML       string `json:"yaml"`
	RoundTrip  bool   `json:"roundTrip"`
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

	var docs []string
	seen := map[string]bool{}
	add := func(d string) {
		if !seen[d] {
			seen[d] = true
			docs = append(docs, d)
		}
	}
	for _, d := range []string{sftpFile, eventFile, dataOnlyFile, flatRefFile, ownRefFile, besideConfigFile, kindCustomFile, heartbeatFile} {
		add(d)
	}
	unsaid := strings.Replace(sftpFile, "active: true\n", "", 1)
	add(unsaid)
	add("---\n" + unsaid + "---\n" + strings.Replace(strings.Replace(sftpFile, "orders-sftp", "orders-two", 1), "active: true", "active: false", 1))
	for _, d := range []string{
		sftpFile + "bogus: 1\n",
		strings.Replace(sftpFile, "  port: 22\n", "  port: 22\n  portt: 23\n", 1),
		strings.Replace(sftpFile, "every: PT5M", "every: 300", 1),
		strings.Replace(sftpFile, "kind: csv", "kind: tsv", 1),
		"- a\n- b\n", "application: [ingest\n",
		strings.Replace(eventFile, "batchSize: 100", "batchSize: 100\n  wrapJson: true", 1),
	} {
		add(d)
	}
	for _, d := range duplicateCases() {
		add(d)
	}
	for _, d := range structuralCases() {
		add(d)
	}
	for _, s := range scalars {
		add(customFile(s))
		add(strings.Replace(unsaid, "name: Orders over SFTP\n", "name: "+s+"\n", 1))
		add(strings.Replace(unsaid, "  port: 22\n", "  port: "+s+"\n", 1))
		add(strings.Replace(unsaid, "  batchSize: 100\n", "  batchSize: "+s+"\n", 1))
		add(strings.Replace(unsaid, "  every: PT5M\n", "  every: "+s+"\n", 1))
		add(strings.Replace(unsaid, "  header: true\n", "  header: "+s+"\n", 1))
		add(unsaid + "active: " + s + "\n")
		add(strings.Replace(unsaid, "code: orders-sftp\n", "code: "+s+"\n", 1))
	}
	// deep nesting, flow and block
	for _, depth := range []int{100, 1000, 9999, 10001} {
		add(customFile(strings.Repeat("[", depth) + strings.Repeat("]", depth)))
		if depth <= 1000 {
			var b strings.Builder
			b.WriteString("application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  kind: mix\n  v:\n")
			for i := 0; i < depth; i++ {
				b.WriteString(strings.Repeat(" ", 4+i) + "a:\n")
			}
			b.WriteString("split:\n  kind: none\ntarget:\n  code: a:b:c:d\n  targetUrl: https://x.example.com\n  pool: p\n  mode: IMMEDIATE\n  batchSize: 1\n")
			add(b.String())
		}
	}
	// a billion laughs, bounded
	laughs := "a: &a [x, x, x, x, x, x, x, x, x, x]\n"
	prev := "a"
	for i, n := range []string{"b", "c", "d", "e", "f", "g"} {
		_ = i
		laughs += n + ": &" + n + " [*" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + ", *" + prev + "]\n"
		prev = n
	}
	add(laughs)

	for _, doc := range docs {
		write("file", parseVector(doc))
	}

	// Large documents: regenerated by the Java test from the same formula
	// (largeDocument), so only the digests of the input and of each file's
	// JSON form are kept.
	for _, n := range []int{1000, 20000} {
		doc := largeDocument(n)
		files, err := ing.ParseFiles([]byte(doc))
		v := map[string]any{"entries": n, "inDigest": digest(doc)}
		if err != nil {
			v["err"] = err.Error()
		} else {
			raw, merr := json.Marshal(files[0])
			if merr != nil {
				panic(merr)
			}
			y, yerr := files[0].YAML()
			if yerr != nil {
				panic(yerr)
			}
			v["jsonDigest"] = digest(string(raw))
			v["yamlDigest"] = digest(string(y))
		}
		write("large", v)
	}

	// The writer over text that needs quoting or a block, as a value, as a key
	// and as a name.
	for _, s := range trickyStrings() {
		q, _ := json.Marshal(s)
		for _, def := range []string{
			`{"name":"X","source":{"kind":"custom","type":"mix","settings":{"v":` + string(q) + `}},"split":{"kind":"none"},"target":{"code":"a:b:c:d"}}`,
			`{"name":"X","source":{"kind":"custom","type":"mix","settings":{` + string(q) + `:"x","z":[` + string(q) + `]}},"split":{"kind":"none"},"target":{"code":"a:b:c:d"}}`,
			`{"name":` + string(q) + `,"source":{"kind":"sqs","region":"eu-west-1","queue":` + string(q) + `},"split":{"kind":"json","arrayPath":` + string(q) + `},"target":{"code":` + string(q) + `,"pool":` + string(q) + `}}`,
		} {
			d, err := ing.ParseDefinition([]byte(def))
			if err != nil {
				panic(fmt.Sprintf("%s: %v", def, err))
			}
			file := ing.File{Application: s, Client: s, Code: s, Definition: d}
			y, err := file.YAML()
			if err != nil {
				write("write", map[string]any{"definition": def, "identity": s, "err": err.Error()})
				continue
			}
			again, err := ing.ParseFiles(y)
			rt := err == nil && len(again) == 1 && again[0].Equal(d) && again[0].Application == s && again[0].Code == s
			write("write", map[string]any{"definition": def, "identity": s, "active": "", "yaml": string(y), "roundTrip": rt})
		}
	}

	// The writer over every definition the model vectors record as parsing.
	if len(os.Args) > 1 {
		f, err := os.Open(os.Args[1])
		if err != nil {
			panic(err)
		}
		gz, err := gzip.NewReader(f)
		if err != nil {
			panic(err)
		}
		sc := bufio.NewScanner(gz)
		sc.Buffer(make([]byte, 1<<20), 1<<26)
		n := 0
		for sc.Scan() {
			var line struct {
				Kind string `json:"kind"`
				V    struct {
					In string `json:"in"`
					OK bool   `json:"ok"`
				} `json:"v"`
			}
			if err := json.Unmarshal(sc.Bytes(), &line); err != nil {
				panic(err)
			}
			if line.Kind != "definition" || !line.V.OK {
				continue
			}
			d, err := ing.ParseDefinition([]byte(line.V.In))
			if err != nil {
				panic(err)
			}
			n++
			var active *bool
			label := ""
			switch n % 3 {
			case 1:
				active, label = new(true), "true"
			case 2:
				active, label = new(false), "false"
			}
			file := ing.File{Application: "ingest", Client: "acme", Code: "x", Active: active, Definition: d}
			y, err := file.YAML()
			if err != nil {
				write("write", map[string]any{"definition": line.V.In, "active": label, "err": err.Error()})
				continue
			}
			again, err := ing.ParseFiles(y)
			rt := err == nil && len(again) == 1 && again[0].Equal(d) && again[0].Application == "ingest" &&
				again[0].Client == "acme" && again[0].Code == "x" && sameActive(again[0].Active, active)
			write("write", writeVector{Definition: line.V.In, Active: label, YAML: string(y), RoundTrip: rt})
		}
		if err := sc.Err(); err != nil {
			panic(err)
		}
	}
}

func sameActive(a, b *bool) bool {
	if a == nil || b == nil {
		return a == nil && b == nil
	}
	return *a == *b
}

func parseVector(doc string) fileVector {
	v := fileVector{In: doc, Files: []json.RawMessage{}, YAML: []string{}}
	if !utf8.ValidString(doc) {
		v.Bytes = base64.StdEncoding.EncodeToString([]byte(doc))
	}
	files, err := ing.ParseFiles([]byte(doc))
	if err != nil {
		v.Err = err.Error()
		return v
	}
	v.OK = true
	for _, f := range files {
		raw, err := json.Marshal(f)
		if err != nil {
			panic(err)
		}
		v.Files = append(v.Files, raw)
		y, err := f.YAML()
		if err != nil {
			v.YAML = append(v.YAML, "error: "+err.Error())
			continue
		}
		v.YAML = append(v.YAML, string(y))
	}
	return v
}

func trickyStrings() []string {
	out := []string{
		"", " ", "  ", "a", "true", "True", "TRUE", "false", "yes", "no", "on", "off", "y", "n", "null", "Null", "~", "123", "-1", "+1", "1.5", "1e3", "1e+21",
		"0x1F", "0o17", "0777", "0b1", "1_000", "1:30", ".inf", ".nan", "-.inf", ".5", "2001-12-14", "2001-12-14 21:59:43.10", "2001-13-45", "<<", "=",
		" lead", "trail ", " both ", "a: b", "a:b", "a :b", "a:", ":a", "- x", "-x", "-", "--", "---", "...", "... x", "#c", "x #c", "x# c", "x#c",
		"*.csv", "*", "&a", "!t", "!", "%x", "@x", "`x", "{a}", "[a]", "a,b", ",", "?", "? x", "?x", "|", ">", "'", "\"", "'quoted'", "\"dq\"", "it's",
		"\t", "a\tb", "\ta", "a\t", "\x01", "\x7f", "\u0085", "\u00a0", "a\u00a0b", "\u2028", "\u2029", "\ufeff", "\ufffd", "\U0001F600", "é", "日本語",
		"\n", "a\n", "a\nb", "a\nb\n", "a\n\n", "a\n\n\n", "\na", " \na", "  a\nb", "a\n b", "a \nb", "a\r\nb", "a\rb", "\r", "a\n\tb", "\ta\nb",
		"from:\n  uri: timer:tick\n", "- from: direct:x\n  steps: []\n", "a\u0085b", "a\u2028b", "line\n# not a comment\n",
		"http://example.com/a?b=c#d", "https://hooks.example.com/orders", "acme:orders:order:received", "$.items", "/in/orders", "PT5M",
		"key: value", "{\"a\":1}", "[1,2]", "null\n", "a  b", "a   ", "\\", "\\n", "a\\b",
	}
	out = append(out, strings.Repeat("x", 200), strings.Repeat("word ", 40), strings.Repeat("a", 127)+"\n", strings.Repeat("k", 129), strings.Repeat("é", 70))
	return out
}

// largeDocument is a flat extension source with n settings; the Java test
// builds the same text.
func largeDocument(n int) string {
	var b strings.Builder
	b.WriteString("application: ingest\nclient: acme\ncode: big\nname: Big\nsource:\n  kind: mix\n")
	for i := 0; i < n; i++ {
		fmt.Fprintf(&b, "  key-%06d: value %d with some text\n", i, i)
	}
	b.WriteString("split:\n  kind: none\ntarget:\n  code: a:b:c:d\n  targetUrl: https://x.example.com\n  pool: p\n  mode: IMMEDIATE\n  batchSize: 1\n")
	return b.String()
}

func digest(s string) string {
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}
