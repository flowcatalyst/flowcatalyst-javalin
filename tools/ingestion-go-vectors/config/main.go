package main

// Differential vectors for the Java port of an ingestion's config entry
// (config.go: ApplyConfig, the effective definition) and of the check of an
// extension's settings (config_schema.go: CheckSettings and the RE2 reading of
// a runtime's patterns). The corpus is every valid inline source the model
// vectors record, turned into a reference and an entry, then mutated field by
// field; the settings checks run every field type over a set of values; the
// patterns are the RE2 and Java regex edges.

import (
	"bufio"
	"compress/gzip"
	"encoding/json"
	"fmt"
	"os"
	"regexp"
	"sort"
	"strings"
	"time"

	ing "ingvec/ing"
)

var w = bufio.NewWriter(os.Stdout)

func emit(kind string, v any) {
	b, err := json.Marshal(map[string]any{"kind": kind, "v": v})
	if err != nil {
		panic(err)
	}
	w.Write(b)
	w.WriteByte('\n')
}

type applyRec struct {
	Def       string        `json:"def"`
	Code      string        `json:"code"`
	Entry     *string       `json:"entry"`
	Secret    bool          `json:"secret"`
	Status    string        `json:"status"`
	Key       string        `json:"key"`
	Problems  ing.Problems  `json:"problems"`
	Effective string        `json:"effective"`
	Warnings  []string      `json:"warnings"`
	UpdatedAt bool          `json:"updatedAt"`
}

var seenApply = map[string]bool{}

func apply(def, code string, entry *string, secret bool) {
	k := def + "\x00" + code + "\x00" + fmt.Sprint(secret) + "\x00"
	if entry != nil {
		k += "e" + *entry
	}
	if seenApply[k] {
		return
	}
	seenApply[k] = true
	d, err := ing.ParseDefinition([]byte(def))
	if err != nil {
		return
	}
	var e *ing.ConfigEntry
	if entry != nil {
		e = &ing.ConfigEntry{Value: *entry, Secret: secret, UpdatedAt: time.Date(2026, 10, 26, 9, 0, 0, 0, time.UTC)}
	}
	r := ing.ApplyConfig(d, code, e)
	eff, err := json.Marshal(r.Definition)
	if err != nil {
		panic(err)
	}
	p := r.Problems
	if p == nil {
		p = ing.Problems{}
	}
	warnings := r.Warnings()
	if warnings == nil {
		warnings = []string{}
	}
	emit("apply", applyRec{Def: def, Code: code, Entry: entry, Secret: secret, Status: string(r.Status), Key: r.Key,
		Problems: p, Effective: string(eff), Warnings: warnings, UpdatedAt: r.UpdatedAt != nil})
}

func str(s string) *string { return &s }

func marshal(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	return string(b)
}

// sources reads every valid inline definition of the model vectors.
func sources(path string) []map[string]any {
	f, err := os.Open(path)
	if err != nil {
		panic(err)
	}
	defer f.Close()
	gz, err := gzip.NewReader(f)
	if err != nil {
		panic(err)
	}
	sc := bufio.NewScanner(gz)
	sc.Buffer(make([]byte, 1<<20), 1<<26)
	var out []map[string]any
	seen := map[string]bool{}
	for sc.Scan() {
		var rec struct {
			Kind string `json:"kind"`
			V    struct {
				OK       bool              `json:"ok"`
				JSON     string            `json:"json"`
				Problems []json.RawMessage `json:"problems"`
			} `json:"v"`
		}
		if json.Unmarshal(sc.Bytes(), &rec) != nil || rec.Kind != "definition" || !rec.V.OK || len(rec.V.Problems) > 0 {
			continue
		}
		var d map[string]any
		if json.Unmarshal([]byte(rec.V.JSON), &d) != nil {
			continue
		}
		src, _ := d["source"].(map[string]any)
		if src == nil || src["config"] != nil {
			continue
		}
		k := marshal(d)
		if seen[k] {
			continue
		}
		seen[k] = true
		out = append(out, d)
	}
	return out
}

func clone(v any) any {
	var out any
	if err := json.Unmarshal([]byte(marshal(v)), &out); err != nil {
		panic(err)
	}
	return out
}

// entryOf is the value an entry holds for an inline source: its settings as
// the source holds them (an extension's settings object itself).
func entryOf(src map[string]any) map[string]any {
	if src["kind"] == "custom" {
		s, _ := clone(src["settings"]).(map[string]any)
		if s == nil {
			s = map[string]any{}
		}
		return s
	}
	e := clone(src).(map[string]any)
	delete(e, "kind")
	return e
}

func reference(src map[string]any, config any) map[string]any {
	ref := map[string]any{"kind": src["kind"], "config": config}
	if src["kind"] == "custom" {
		ref["type"] = src["type"]
	}
	return ref
}

var wrongValues = []any{"x", "", 5, 1.5, -1, true, nil, []any{}, map[string]any{}, []any{1}, []any{"a"},
	map[string]any{"a": 1}, map[string]any{"name": "s"}, map[string]any{"name": 5}, "PT5M", "https://h.example.com/x"}

// mutations are the entry with one field (at any depth) changed, removed or
// joined by an unknown one.
func mutations(entry map[string]any) []map[string]any {
	var out []map[string]any
	var walk func(path []string, node map[string]any)
	walk = func(path []string, node map[string]any) {
		keys := make([]string, 0, len(node))
		for k := range node {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			for _, v := range wrongValues {
				m := clone(entry).(map[string]any)
				at(m, path)[k] = v
				out = append(out, m)
			}
			m := clone(entry).(map[string]any)
			delete(at(m, path), k)
			out = append(out, m)
			if child, ok := node[k].(map[string]any); ok {
				walk(append(append([]string{}, path...), k), child)
			}
		}
		m := clone(entry).(map[string]any)
		at(m, path)["bogus"] = "x"
		out = append(out, m)
	}
	walk(nil, entry)
	return out
}

func at(m map[string]any, path []string) map[string]any {
	for _, p := range path {
		m = m[p].(map[string]any)
	}
	return m
}

func applyCorpus(vectors string) {
	const code = "orders"
	defs := sources(vectors)
	perKind := map[string]int{}
	for _, d := range defs {
		src := d["source"].(map[string]any)
		kind := fmt.Sprint(src["kind"])
		target, _ := d["target"].(map[string]any)
		url, _ := target["targetUrl"].(string)
		entry := entryOf(src)

		// The reference with the definition's URL; the entry without one.
		ref := clone(d).(map[string]any)
		ref["source"] = reference(src, "vendor")
		apply(marshal(ref), code, str(marshal(entry)), false)
		apply(marshal(ref), code, nil, false)
		apply(marshal(d), code, nil, false)
		apply(marshal(d), code, str(marshal(entry)), false)

		// The URL in the entry, not the definition.
		noURL := clone(ref).(map[string]any)
		withURL := clone(entry).(map[string]any)
		if t, ok := noURL["target"].(map[string]any); ok {
			delete(t, "targetUrl")
		}
		if url != "" {
			withURL["targetUrl"] = url
		}
		own := clone(noURL).(map[string]any)
		own["source"] = reference(src, true)
		apply(marshal(own), code, str(marshal(withURL)), false)
		apply(marshal(noURL), code, str(marshal(entry)), false)       // neither gives a URL
		apply(marshal(ref), code, str(marshal(withURL)), false)       // both give one
		apply(marshal(noURL), code, str(marshal(withURL)), true)      // a SECRET row

		perKind[kind]++
		if perKind[kind] > 6 {
			continue
		}
		for _, m := range mutations(withURL) {
			apply(marshal(noURL), code, str(marshal(m)), false)
		}
		for _, u := range []any{5, nil, "nope", "ftp://x.example.com", "", "https://", "https://u:p@h.example.com/x", true, []any{"a"}} {
			m := clone(entry).(map[string]any)
			m["targetUrl"] = u
			apply(marshal(noURL), code, str(marshal(m)), false)
			apply(marshal(ref), code, str(marshal(m)), false)
		}
		for _, extra := range []string{"kind", "config", "Kind", "TargetURL", "targetURL", "type", "settings"} {
			m := clone(withURL).(map[string]any)
			m[extra] = kind
			apply(marshal(noURL), code, str(marshal(m)), false)
		}
	}
	// Values that are not an object of settings, for each kind.
	for _, d := range defs {
		src := d["source"].(map[string]any)
		kind := fmt.Sprint(src["kind"])
		if perKind[kind] < 0 {
			continue
		}
		perKind[kind] = -1
		ref := clone(d).(map[string]any)
		ref["source"] = reference(src, true)
		for _, v := range []string{`[1]`, `nope`, `null`, `"s"`, `5`, `{}`, `true`, ` {"a":1} `, `{"a":1}x`, `{"a":1}{}`, `{"a":1e400}`,
			`{"a":[1e400]}`, `{"a":{"b":1e400}}`, `{"a":-0}`, `{"a":1E2}`, `{"a":"\u0000"}`, `{"a":"\ud800"}`,
			`{"a":1,"a":"x"}`, `{"port":"s3cr3t-port"}`, `{"port":1.5}`, `{"port":99999999999999999999}`,
			`{"host":"h.example.com","port":1.5,"targetUrl":"https://h.example.com/x"}`,
			`{"hostt":"h.example.com","targetUrl":"https://h.example.com/x"}`,
			`{"credential":"x"}`, `{"credential":{"name":5}}`, `{"credential":{"secretAccessKey":5}}`, `{"auth":"x"}`,
			`{"auth":{"kind":"basic","username":5}}`, `{"auth":{"kind":"nope"}}`, `{"auth":{"kind":"login","password":"x"}}`,
			`{"track":{"kind":"status","pending":5}}`, `{"results":{"kind":"header","name":5}}`, `{"headers":[{"name":5}]}`,
			`{"headers":"x"}`, `{"headers":[5]}`, `{"every":5}`, `{"every":"5m"}`, `{"rateLimit":{"per":"x"}}`,
			`{"rateLimit":{"requests":"x"}}`, `{"accept":{"contentTypes":[5]}}`, `{"extraFields":{"a":5}}`,
			`{"auth":{"kind":"login","extraFields":"x"}}`, `{"cursor":{"from":5}}`, `{"maxRows":1e3}`, `{"port":-1}`,
		} {
			apply(marshal(ref), code, str(v), false)
		}
		// A setting nested deeper than Jackson reads by default.
		deep := strings.Repeat(`{"a":`, 600) + `1` + strings.Repeat(`}`, 600)
		apply(marshal(ref), code, str(`{"deep":`+deep+`}`), false)
	}
	// The Go tests' own definitions.
	withoutURL := func(source string) string {
		return `{"name":"Orders","source":` + source + `,"split":{"kind":"none"},"target":{"code":"acme:orders:order:received","pool":"orders","mode":"IMMEDIATE","batchSize":100}}`
	}
	event := `{"name":"Orders","source":{"kind":"sqs","config":"orders"},"split":{"kind":"none"},"target":{"kind":"EVENT","code":"acme:orders:order:received","batchSize":100,"wrapNonJson":true}}`
	for _, c := range []struct{ def, entry string }{
		{withoutURL(`{"kind":"sftp","config":"vendor"}`), `{"host":"sftp.example.com","port":22,"directory":"/in","username":"feed","credential":{"name":"sftp-password"},"every":"PT5M","knownHosts":"sftp.example.com ssh-ed25519 AAAA","targetUrl":"https://hooks.example.com/orders"}`},
		{withoutURL(`{"kind":"sftp","config":"k"}`), `{"host":"sftp.example.com","port":22,"directory":"/in","username":"feed","credential":{"name":"sftp-password"},"every":"PT5M","targetUrl":"https://hooks.example.com/orders"}`},
		{withoutURL(`{"kind":"sqs","config":"k"}`), `{"region":"eu-west-1","queue":"orders-q","targetUrl":"https://hooks.example.com/orders"}`},
		{withoutURL(`{"kind":"custom","type":"acme-orders","config":"k"}`), `{"baseUrl":"https://erp.example.com","org":"42","apiKey":"erp-key","registrations":["a","b"],"targetUrl":"https://hooks.example.com/orders"}`},
		{withoutURL(`{"kind":"custom","type":"acme-orders","config":"k"}`), `{"targetUrl":"https://hooks.example.com/orders"}`},
		{withoutURL(`{"kind":"custom","type":"acme","config":"k"}`), `{"a":[1],"targetUrl":"https://h.example.com/x"}`},
		{withoutURL(`{"kind":"custom","type":"acme","config":"k"}`), `{"a":{"b":[{"c":null}]},"n":12345678901234567890,"targetUrl":"https://h.example.com/x"}`},
		{withoutURL(`{"kind":"custom","type":"acme","config":"k"}`), `{"a":"x","targetUrl":null}`},
		{event, `{"region":"eu-west-1","queue":"orders-q","targetUrl":"https://hooks.example.com/orders"}`},
		{event, `{"region":"eu-west-1","queue":"orders-q"}`},
		{event, `{"region":"eu-west-1","queue":"orders-q","targetUrl":5}`},
	} {
		apply(c.def, "orders", str(c.entry), false)
		apply(c.def, "vendor", str(c.entry), false)
	}
}

// ── CheckSettings ─────────────────────────────────────────────────────────

type checkRec struct {
	Fields   string       `json:"fields"`
	Settings string       `json:"settings"`
	Parsed   bool         `json:"parsed"`
	Problems ing.Problems `json:"problems"`
}

func check(fields, settings string) {
	f, ok := ing.ParseSettingFields(json.RawMessage(fields))
	var m map[string]any
	if err := json.Unmarshal([]byte(settings), &m); err != nil {
		panic(settings + ": " + err.Error())
	}
	p := ing.Problems{}
	if ok {
		if got := ing.CheckSettings(f, m); got != nil {
			p = got
		}
	}
	emit("check", checkRec{Fields: fields, Settings: settings, Parsed: ok, Problems: p})
}

var values = []string{`"abc"`, `"ABC"`, `""`, `"  "`, `"\t"`, `" "`, `"a\nb"`, `5`, `0`, `-3`, `1.5`, `1e18`, `-1e18`,
	`1000000000000000001`, `1e19`, `1e300`, `-0`, `0.1`, `100000`, `1000000`, `1e21`, `1e-7`, `true`, `false`, `null`,
	`[]`, `["A"]`, `["A","BB"]`, `["a",2]`, `["A",true]`, `["A",null]`, `["A",[1,2]]`, `["A",{"b":1,"a":"x"}]`,
	`["A",1.5]`, `["A",1e21]`, `["A",1e6]`, `["A",123456]`, `["A",1e-5]`, `["A",0.0001]`, `["A",-0]`,
	`{"a":1}`, `"7"`, `"-7"`, `"+7"`, `"07"`, `"٣"`, `"1234567890123456789"`, `"123456789012345678"`, `"five"`,
	`"PT5M"`, `"PT1S"`, `"PT2H"`, `"P1D"`, `"pt5m"`, `"PT30S"`, `"PT1H"`, `"5 minutes"`, `"PT"`, `"P"`,
	`"https://x.example.com/a"`, `"HTTPS://X.example.com"`, `"ftp://x.example.com"`, `"https://"`, `"http://h:99999"`,
	`"https://[::1]/x"`, `"http://a b"`, `"https://%zz"`, `"fast"`, `"slow"`, `"Fast"`, `"erp-key"`}

func checkCorpus() {
	fieldSets := []string{
		`[{"name":"v","type":"TEXT"}]`,
		`[{"name":"v","type":"TEXT","pattern":"[a-z]{2,5}"}]`,
		`[{"name":"v","type":"TEXT","pattern":"[a-z]{2,5}","rule":"must be lower case"}]`,
		`[{"name":"v","type":"TEXT","required":true}]`,
		`[{"name":"v","type":"TEXT","required":true,"defaultValue":"x"}]`,
		`[{"name":"v","type":"MULTILINE"}]`,
		`[{"name":"v","type":"MULTILINE","required":true}]`,
		`[{"name":"v","type":"CHOICE","choices":["fast","slow"]}]`,
		`[{"name":"v","type":"CHOICE"}]`,
		`[{"name":"v","type":"INTEGER"}]`,
		`[{"name":"v","type":"INTEGER","min":"1","max":"10"}]`,
		`[{"name":"v","type":"INTEGER","min":"1"}]`,
		`[{"name":"v","type":"INTEGER","max":"10"}]`,
		`[{"name":"v","type":"INTEGER","min":"x","max":"+10"}]`,
		`[{"name":"v","type":"INTEGER","min":"1","max":"10","rule":"one to ten"}]`,
		`[{"name":"v","type":"BOOLEAN"}]`,
		`[{"name":"v","type":"DURATION"}]`,
		`[{"name":"v","type":"DURATION","min":"PT30S","max":"PT1H"}]`,
		`[{"name":"v","type":"DURATION","min":"PT30S"}]`,
		`[{"name":"v","type":"DURATION","max":"PT1H","rule":"at most an hour"}]`,
		`[{"name":"v","type":"DURATION","min":"nope","max":"PT1H"}]`,
		`[{"name":"v","type":"URL"}]`,
		`[{"name":"v","type":"SECRET"}]`,
		`[{"name":"v","type":"SECRET","required":true}]`,
		`[{"name":"v","type":"LIST"}]`,
		`[{"name":"v","type":"LIST","pattern":"[A-Z]+","min":"1","max":"3"}]`,
		`[{"name":"v","type":"LIST","min":"2"}]`,
		`[{"name":"v","type":"LIST","max":"1","rule":"one at most"}]`,
		`[{"name":"v","type":"LIST","pattern":"[A-Z]+","rule":"upper case"}]`,
		`[{"name":"v","type":"WHATEVER"}]`,
		`[{"name":"v","type":"text"}]`,
	}
	for _, f := range fieldSets {
		for _, v := range values {
			check(f, `{"v":`+v+`}`)
		}
		check(f, `{}`)
		check(f, `{"other":1}`)
	}
	// Several fields and settings at once, in their orders.
	multi := `[{"name":"b","type":"INTEGER","required":true},{"name":"a","type":"BOOLEAN"},{"name":"c","type":"TEXT","required":true},{"name":"b","type":"TEXT"}]`
	for _, s := range []string{`{}`, `{"a":"x","z":1,"y":2,"Z":3,"é":4}`, `{"b":"x","c":"  "}`, `{"b":3,"a":true,"c":"x"}`} {
		check(multi, s)
	}
	// What a runtime reports that is not a field list.
	for _, f := range []string{``, `null`, `[]`, `{}`, `"x"`, `[1]`, `[null]`, `[{"name":5}]`, `[{"NAME":"v","Type":"TEXT","REQUIRED":true}]`,
		`[{"name":"v","type":"TEXT","choices":null}]`, `[{"name":"v","type":"CHOICE","choices":["a",null]}]`} {
		if f == `` {
			continue
		}
		check(f, `{"v":"a"}`)
		check(f, `{}`)
	}
	// Go's own tests.
	fields := `[{"name":"text","type":"TEXT","pattern":"[a-z]{2,5}"},{"name":"lines","type":"MULTILINE"},{"name":"mode","type":"CHOICE","choices":["fast","slow"]},{"name":"count","type":"INTEGER","min":"1","max":"10"},{"name":"flag","type":"BOOLEAN"},{"name":"every","type":"DURATION","min":"PT30S","max":"PT1H"},{"name":"site","type":"URL"},{"name":"key","type":"SECRET"},{"name":"regs","type":"LIST","pattern":"[A-Z]+","min":"1","max":"3"}]`
	check(fields, `{"text":"abc","lines":"a\nb","mode":"fast","count":5,"flag":true,"every":"PT5M","site":"https://x.example.com/a","key":"erp-key","regs":["A","BB"]}`)
	check(fields, `{"text":5,"lines":5,"mode":1,"count":"five","flag":"true","every":300,"site":"ftp://x","key":["a"],"regs":"A","nope":1}`)
}

// ── Patterns ──────────────────────────────────────────────────────────────

type reRec struct {
	Pattern  string `json:"pattern"`
	Text     string `json:"text"`
	Compiles bool   `json:"compiles"`
	Match    bool   `json:"match"`
}

var patterns = []string{
	`[a-z]{2,5}`, `[A-Z]+`, `abc`, `a.c`, `a|b`, `(a|b)+`, `(?:ab)*`, `a?b`, `a{3}`, `a{2,}`, `a{,3}`, `a{1001}`, `a{1000}`,
	`a{2,1}`, `\d+`, `\D`, `\w+`, `\W`, `\s`, `\S`, `[\s]`, `[^\s]`, `\b`, `a\b`, `\Bb`, `^a$`, `a$`, `^a`, `\Aa\z`, `a\Z`,
	`(?i)abc`, `(?i:a)b`, `(?s).`, `(?m)^a$`, `(?U)a+`, `(?x)a b`, `(?-i)a`, `(?i)k`, `(?i)s`, `.`, `.+`, `[.]`, `\.`, `\\`,
	`[[:alpha:]]+`, `[[:^digit:]]`, `[[:word:]]`, `\pL+`, `\p{L}+`, `\PL`, `\p{Greek}`, `\p{IsGreek}`, `\p{Lu}`, `\p{^Lu}`,
	`\p{InGreek}`, `\p{Alpha}`, `\p{javaLowerCase}`, `[a-z&&[^b]]`, `[a[b]]`, `[]a]`, `[^]a]`, `[a-]`, `[-a]`, `[a\-z]`,
	`[\d-z]`, `[z-a]`, `\x41`, `\x{41}`, `\x{10FFFF}`, `A`, `\0`, `\012`, `\1`, `(a)\1`, `\Q.*\E`, `\Qab`, `a++`, `a*+`,
	`a?+`, `a{2}+`, `a**`, `(?=a)a`, `(?!b)a`, `(?<=a)b`, `(?<!a)b`, `(?<name>a)`, `(?P<name>a)`, `(?P=name)`, `(?>a)`,
	`\k<name>`, `(?<name>x)\k<name>`, `\h`, `\v`, `\R`, `\X`, `\G`, `\e`, `\cA`, `\a`, `\f`, `\t`, `\n`, `\r`, `\z`, `\C`,
	`*a`, `a)`, `(a`, `[a`, `a{`, `a{1`, `a{x}`, `{1}`, `x{2}{3}`, `()`, `(|a)`, `|`, ``, `a||b`, `[\b]`, `\Q\E`, `\pN`,
	`[\p{L}\d]`, `[^\x00-\x7F]`, `é+`, `[é-ü]`, `\$`, `\^`, `a\$`, `[$^]`, `[\[\]]`, `\#`, `\-`, `\_`, `\@`, `\:`, `\ `,
	`a#b`, `(?i)[a-z]`, `(?i)[^a-z]`, `(?i)é`, `(?is)a.b`, `(?i-s)a`, `(?:)`, `(?)`, `(?i)`, `a(?i)b`, `[[:ascii:]]`,
	`[[:blank:]]`, `[[:cntrl:]]`, `[[:graph:]]`, `[[:lower:]]`, `[[:print:]]`, `[[:punct:]]`, `[[:space:]]`, `[[:upper:]]`,
	`[[:xdigit:]]`, `[[:alnum:]]`, `[[:foo:]]`, `[:alpha:]`, `[a-z]{2,5}?`, `a+?`, `a*?b`, `\pZ`, `\p{Zs}`, `\p{Han}`,
	`\p{Latin}+`, `[\w.-]+@[\w.-]+`, `^[A-Z]{2}[0-9]{2}$`, `[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}`,
	`(?<a>x)(?<a>y)`, `(?P<a>x)(?P<a>y)`, `(?<1a>x)`, `\8`, `[\8]`, `\_`, `\y`, `\o{12}`, `\N{LATIN SMALL LETTER A}`,
	`\p{IsLatin}`, `\p{sc=Latin}`, `\p{script=Latin}`, `\p{L&}`, `\p{Any}`, `[\Q]\E]`, `[\x{100}-\x{200}]`, `\x`, `\xg`,
	`(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)\10`, `(?i)ǅ`, `(?i)ß`, `(?i)ſ`, `(?i)K`,
	`(?i)İ`, `(?i)ı`, `(?i)[İı]`, `(?i)[^İ]`, `(?m)a\n^`, `(?m)\n^`, `(?m)^$`, `(?m)a$\n`, `(?m)^a\n^$`,
	`(?i)\w`, `(?i)\W`, `(?i)[\w]`, `(?i)[^\w]`, `(?i)\w+`,
}

var texts = []string{"", "a", "b", "ab", "abc", "ABC", "aB", "aaa", "aaaa", "a\n", "\n", "a\nb", "a b", "ab ", "1", "12",
	"x", "é", "ü", "ǆ", "ss", "S", "s", "k", "K", "ſ", "K", " ", " ", "\t", "\v", "\f", "\r", "\u0085", " ",
	".*", "\\", "$", "^", "-", "]", "[", "&", "#", "a#b", "A", "λ", "Λ", "漢", "a@b.c", "AB12", "\x00", "\x41", "\U0010FFFF",
	"_", "a_b", "aa", "xyz", "abcabc", ")", "b]", "0", "9", "😀", "á", "İ", "ı", "i", "I"}

func reCorpus() {
	for _, p := range patterns {
		re, err := regexp.Compile("^(?:" + p + ")$")
		for _, t := range texts {
			rec := reRec{Pattern: p, Text: t, Compiles: err == nil}
			if err == nil {
				rec.Match = re.MatchString(t)
			}
			emit("re", rec)
		}
	}
}

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: main <go-vectors.jsonl.gz>")
		os.Exit(2)
	}
	applyCorpus(os.Args[1])
	checkCorpus()
	reCorpus()
	if err := w.Flush(); err != nil {
		panic(err)
	}
}
