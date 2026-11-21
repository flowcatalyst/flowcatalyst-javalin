// Command main writes the Go platform's answers for the pure rules of ingestion traces as JSON
// lines (gen-traces.sh), one object per case with a "t" naming the rule.
package main

import (
	"bufio"
	"encoding/json"
	"os"
	"strings"
	"time"

	ing "ingvec/ing"
)

var out = bufio.NewWriter(os.Stdout)

func emit(v map[string]any) {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	out.Write(b)
	out.WriteByte('\n')
}

func main() {
	defer out.Flush()
	withhold()
	traceData()
	clean()
	recordAt()
	recordID()
	limiter()
	parseTime()
	cursors()
}

// withhold: what a reader without view-bodies sees of a record, for every kind over every data.
func withhold() {
	urls := []string{"https://u:p@api.example.com/trips?token=abc", "/p?q=1", "p?q", "trips#x", "https://h/a%2Fb?x", "https://h/a b",
		"http://h", "", "mailto:x@y?subject=s", "//h/p?q", "https://[::1]:8080/x?y", "relative/path?x", "%zz?x", "https://h/%zz",
		"ftp://h/f;type=a", "https://h/日本?x", "/a/../b?c", "?onlyquery", "#onlyfrag", ":", "a:b/c?d", "C:\\path?x",
		"https://h/<x>?q", "https://h/a&b", "HTTPS://H/Up?x", "https://h:99999/x", "/%41b?x", "/a%20b", "https://h/a+b?c=d",
		"https://h?x", "https://h#x", "/x\u2028y", "javascript:alert(1)", "https://user@h/p", "http://[fe80::1%25en0]/p?x"}
	var datas []string
	for _, u := range urls {
		b, _ := json.Marshal(u)
		datas = append(datas, `{"client":"mix","request":{"method":"GET","url":`+string(b)+`,"headers":{"Authorization":["Bearer s"]},"body":"SECRET","bodyBytes":6,"bodyTruncated":true},"response":{"status":200,"headers":{"Set-Cookie":["c"]},"body":"SECRET","bodyBytes":15,"bodyTruncated":false},"durationMs":85,"attempt":2,"failure":null}`)
	}
	datas = append(datas,
		`{"request":{"method":"POST","url":"/p?q=1"},"response":null,"durationMs":3,"attempt":1,"failure":"TIMEOUT"}`,
		`"SECRET"`, `null`, `[]`, `[1]`, `5`, `true`, `{}`, `{"client":null}`, `{"client":5}`, `{"request":"x"}`, `{"request":[1]}`,
		`{"request":null,"response":null}`, `{"response":"x"}`, `{"response":[]}`, `{"response":{"status":"200"}}`,
		`{"response":{"status":200.5}}`, `{"response":{"status":1e2}}`, `{"response":{"status":-1}}`, `{"response":{"status":0}}`,
		`{"request":{"bodyBytes":-1}}`, `{"request":{"bodyBytes":9223372036854775807}}`, `{"request":{"bodyBytes":9223372036854775808}}`,
		`{"durationMs":null,"attempt":null}`, `{"attempt":true}`, `{"failure":5}`, `{"failure":""}`, `{"failure":"é<x>"}`,
		`{"Client":"upper","REQUEST":{"Method":"PUT","URL":"/u?x"},"Response":{"Status":201},"DurationMS":4,"ATTEMPT":3,"Failure":"F"}`,
		`{"client":"a","Client":"b"}`, `{"Client":"b","client":"a"}`, `{"ſtatus":1,"response":{"ſtatus":204}}`,
		`{"request":{"method":"GET"},"Request":{"url":"/merged?x"}}`, `{"response":{"status":200},"Response":null}`,
		`{"Response":null,"response":{"status":200}}`, `{"failure":"F","Failure":null}`, `{"client":"<a&b>\u2028"}`,
		`{"request":{"method":" GET ","url":"/p"}}`, `{"request":{"method":"","url":""},"response":{"status":500}}`,
		`{"request":{"method":"GET","url":"/p","extra":{"deep":[1,{"x":"SECRET"}]}},"unknown":"SECRET"}`,
		`{"request":{"method":"GET","url":"/p"},"durationMs":1.0}`, `{"request":{"method":"GET","url":"/p"},"durationMs":-0}`,
		`{"client":"é","request":{"method":"\u00e9","url":"/\u00e9?x"}}`, `{"client":"\ud83d\ude00"}`,
	)
	// exchange
	datas = append(datas,
		`{"source":{"file":"SECRET.csv"},"identity":"i","payloadBytes":120,"payload":"SECRET","records":3,"jobs":2,"outcome":"failed","error":"SECRET"}`,
		`{"records":"3"}`, `{"outcome":5}`, `{"payloadBytes":1.5}`, `{"Outcome":"ok","RECORDS":7}`, `{"outcome":"<&>"}`,
		`{"outcome":""}`, `{"jobs":null,"outcome":null}`,
	)
	// poll
	datas = append(datas,
		`{"durationMs":9,"httpCalls":1,"payloads":0,"outcome":"failed","error":"SECRET"}`, `{"outcome":"ok"}`, `{"error":null}`,
		`{"Error":"x"}`, `{"a": "<b>", "b": [1, 2], "c": {"x": 1.50}, "error": "e"}`,
		`{"é":1,"z":2,"A":3,"😀":4,"～":5,"ｚ":6}`, `{"a":1,"a":2}`, `{"\u0065rror":"x","b":1}`, `{"a\"b":1,"a\\b":2}`,
		`{ "x" : 1 , "y" : [ ] }`, `{"k":"\u2028\u2029"}`, `{"k":"\\u003c"}`, `{"k":1e400}`, `{"k":-0.0}`, `{"k":100000000000000000000000}`,
	)
	kinds := []string{"http", "exchange", "poll", "error", "mystery", "", "HTTP"}
	for _, k := range kinds {
		for _, d := range datas {
			for _, m := range []string{"GET https://u:p@h/x?token=abc -> 200", ""} {
				r := ing.TraceLogRecord{Kind: k, Message: m, Data: []byte(d)}
				red := ing.WithholdTraceDetail(&r)
				v := map[string]any{"t": "withhold", "kind": k, "message": m, "in": d, "outMessage": r.Message, "redacted": red}
				if r.Data != nil {
					v["out"] = string(r.Data)
				}
				emit(v)
			}
		}
		// no data at all
		r := ing.TraceLogRecord{Kind: k, Message: "m"}
		red := ing.WithholdTraceDetail(&r)
		v := map[string]any{"t": "withhold", "kind": k, "message": "m", "outMessage": r.Message, "redacted": red}
		if r.Data != nil {
			v["out"] = string(r.Data)
		}
		emit(v)
	}
}

// traceData: what a record's data is stored as.
func traceData() {
	ins := []string{`{"a":"b\u0000"}`, `"\\u0000"`, `"\\\u0000"`, `["\u0000\u0000"]`, `null`, ` null `, `  {}  `, `{}`, `[]`, `1`, `"x"`,
		`{"x":"` + strings.Repeat("y", 30) + `"}`, `{"x":"éé"}`, `{"x":"😀😀😀"}`, `"\u00e9"`, `"é"`, `{"a" : 1}`, ""}
	for _, max := range []int{10, 12, 16, 20, 40, ing.MaxTraceData} {
		for _, in := range ins {
			got := ing.Data(json.RawMessage(in), max)
			v := map[string]any{"t": "data", "in": in, "max": max}
			if got != nil {
				v["out"] = string(got)
			}
			emit(v)
		}
	}
	big := `{"x":"` + strings.Repeat("y", ing.MaxTraceData) + `"}`
	emit(map[string]any{"t": "data", "in": big, "max": ing.MaxTraceData, "out": string(ing.Data(json.RawMessage(big), ing.MaxTraceData))})
	exact := `"` + strings.Repeat("z", ing.MaxTraceData-2) + `"`
	emit(map[string]any{"t": "data", "in": exact, "max": ing.MaxTraceData, "out": string(ing.Data(json.RawMessage(exact), ing.MaxTraceData))})
}

// clean: a text as the JSON decoder hands it over, cleaned and cut.
func clean() {
	ins := []string{`"plain"`, `"a\u0000b"`, `"\u0000"`, `"a\ud800b"`, `"\udc00"`, `"\ud83d\ude00x"`, `"e\u0301"`, `"éééé"`,
		`"😀😀😀"`, `"abc"`, `""`, `"\u0000\u0000x"`, `"x\ud83d"`}
	for _, in := range ins {
		var s string
		if err := json.Unmarshal([]byte(in), &s); err != nil {
			panic(err)
		}
		for _, n := range []int{0, 1, 2, 3, 100} {
			emit(map[string]any{"t": "clean", "in": in, "n": n, "out": ing.Clean(s, n)})
		}
	}
	// newTraceRecord's version clamp and level default
	for _, v := range []int{-4, 0, 1, 1 << 30, 1<<30 + 1, 1 << 40} {
		for _, l := range []string{"info", "warn", "error", "loud", "INFO", ""} {
			r := ing.NewRecord("rt", ing.IngestionTraceRecord{Version: v, Level: l, Kind: "poll", CaptureID: "c", IngestionID: "i", WindowID: "w"}, time.Unix(0, 0), time.Unix(0, 0))
			emit(map[string]any{"t": "record", "version": v, "level": l, "outVersion": r.Version, "outLevel": r.Level})
		}
	}
}

// recordAt: a runtime's `at` bounded by the arrival time.
func recordAt() {
	for _, now := range []time.Time{time.Date(2026, 10, 30, 12, 0, 0, 0, time.UTC), time.Date(2026, 10, 30, 12, 0, 0, 123456789, time.UTC)} {
		base := now.UnixMilli()
		offsets := []int64{0, -1, 1, 59_000, 60_000, 60_001, 59_999, -3_599_999, -3_600_000, -3_600_001, -7_200_000, 300_000}
		for _, o := range offsets {
			at, ok := ing.RecordAt(base+o, now)
			emit(map[string]any{"t": "at", "nowNanos": now.UnixNano(), "ms": base + o, "ok": ok, "atNanos": at.UnixNano()})
		}
		for _, ms := range []int64{0, 1, 1 << 62, -1} {
			at, ok := ing.RecordAt(ms, now)
			v := map[string]any{"t": "at", "nowNanos": now.UnixNano(), "ms": ms, "ok": ok}
			if ok {
				v["atNanos"] = at.UnixNano()
			}
			emit(v)
		}
	}
}

func recordID() {
	ids := []string{"8d3c1f2e-aaaa-bbbb-cccc-0123456789ab", "", "short", strings.Repeat("a", 15), strings.Repeat("a", 16),
		strings.Repeat("a", 64), strings.Repeat("a", 65), "has space in it 123456", "semi;colon;colon;1234", "01HZXK4V6M5W2Q8R9T3Y7B1C0D",
		"abcdefghijklmnop\n", "abcdefghijklmnop.q", "abcdefghijklmnop_-", "١٢٣٤٥٦٧٨٩٠١٢٣٤٥٦", "ABCDEFGHIJKLMNOPé"}
	for _, id := range ids {
		got := ing.RecordID(id)
		emit(map[string]any{"t": "id", "in": id, "kept": got != "itr_FRESH", "out": got})
	}
}

func limiter() {
	type step struct {
		id string
		n  int
		ms int64
	}
	runs := [][]step{
		{{"a", 120, 0}, {"a", 10, 0}, {"b", 50, 0}, {"a", 100, 500}, {"a", 100, 3_600_000}},
		{{"a", 50, 0}, {"a", 1, 10}, {"a", 1, 20}, {"a", 1, 30}, {"a", 5, 100}, {"a", 3, 50}, {"a", 3, 150}},
		{{"a", 0, 0}, {"a", 60, 0}, {"a", 60, 1000}, {"a", 60, 999}, {"a", 60, 2001}, {"a", 1, 2001}},
		{{"x", 49, 0}, {"x", 2, 0}, {"x", 2, 19}, {"x", 2, 21}, {"x", 2, 40}, {"x", 100, 100000}},
	}
	for k, run := range runs {
		var l ing.Limiter
		t0 := time.Date(2026, 10, 30, 12, 0, 0, 0, time.UTC)
		var got []int
		for _, s := range run {
			got = append(got, l.Take(s.id, s.n, t0.Add(time.Duration(s.ms)*time.Millisecond)))
		}
		var steps [][]any
		for _, s := range run {
			steps = append(steps, []any{s.id, s.n, s.ms})
		}
		emit(map[string]any{"t": "limit", "run": k, "steps": steps, "granted": got})
	}
}

func parseTime() {
	ins := []string{"", "  ", "0", "-5", "+5", "1730289600000", "9223372036854775807", "9223372036854775808", "1e3", "0x10",
		"2026-10-30T10:00:00Z", "2026-10-30T10:00:00.5Z", "2026-10-30T10:00:00,5Z", "2026-10-30T10:00:00.1234567891Z",
		"2026-10-30T10:00Z", "2026-10-30t10:00:00z", "2026-10-30T10:00:00z", "2026-10-30 10:00:00Z", "2026-10-30T10:00:00+05:30",
		"2026-10-30T10:00:00+24:00", "2026-10-30T10:00:00-23:59", "2026-10-30T10:00:00+23:60", "2026-02-30T00:00:00Z",
		"2024-02-29T00:00:00Z", "2026-10-30T24:00:00Z", "2026-10-30T10:00:60Z", "10000-01-01T00:00:00Z", "0000-01-01T00:00:00Z",
		" 2026-10-30T10:00:00Z ", "\u00a02026-10-30T10:00:00Z", "2026-10-30T10:00:00.Z", "2026-10-30T10:00:00+0530",
		"2026-10-30T10:00:00", "2026-10-30", "yesterday", "2026-1-30T10:00:00Z", "2026-10-30T10:00:00.000000001Z",
		"2026-10-30T10:00:00+05:30:00", "2026-10-30T10:00:00 Z", "2026-10-30T10:00:00.5+01:00", "-0001-01-01T00:00:00Z",
		"2026-10-30T10:00:00-00:00", "2026-10-30T10:00:00+99:99", "2026-10-30T10:00:00+25:00", "2026-10-30T10:00:00-99:00",
		"2026-10-30T10:00:00+00:99", "2026-10-30T10:00:00,Z", "2026-10-30T10:00:00.5,5Z", "2026-13-01T00:00:00Z", "2026-00-01T00:00:00Z", "2026-10-00T00:00:00Z", "١٢"}
	for _, in := range ins {
		t, err := ing.ParseTime("since", in)
		v := map[string]any{"t": "time", "in": in}
		switch {
		case err != nil:
			v["error"] = err.(interface{ Error() string }).Error()
		case t == nil:
			v["none"] = true
		default:
			v["sec"] = t.Unix()
			v["nano"] = t.Nanosecond()
		}
		emit(v)
	}
}

func cursors() {
	for _, c := range []ing.TraceCursor{{At: time.Date(2026, 10, 30, 12, 0, 0, 123456789, time.UTC), ID: "itr_abc"},
		{At: time.Unix(0, 0), ID: "x:y"}, {At: time.Unix(-5, 999), ID: "é"}, {At: time.Date(1969, 12, 31, 23, 59, 59, 999999, time.UTC), ID: "z"}} {
		emit(map[string]any{"t": "encode", "sec": c.At.Unix(), "nano": c.At.Nanosecond(), "id": c.ID, "out": ing.Encode(c)})
	}
	ins := []string{"", "junk", "MTIzOml0cl94", "MTIzOml0cl94=", "MTIz\nOml0cl94", "MTIz\rOml0cl94", "LTU6eA", "YWJjOng", "Ong", "NTo",
		"NQ", "NTphOmI", "MTIzOml0cl94==", "MTIzOml0cl9", "MTIzOml0cl9+", "MTIzOml0cl9/", "MTIzOml0cl9-", "MTIzOml0cl9_", " MTIzOml0cl94",
		"KzU6eA", "OTIyMzM3MjAzNjg1NDc3NTgwODp4", "MDA1Ong", "LTA6eA", "MTIzOng", "MTIzOng=", "MTIzOng==", "MTIzOnh5", "MTIzOnh5="}
	for _, in := range ins {
		c, err := ing.Decode(in)
		v := map[string]any{"t": "decode", "in": in}
		switch {
		case err != nil:
			v["error"] = err.Error()
		case c == nil:
			v["none"] = true
		default:
			v["sec"] = c.At.Unix()
			v["nano"] = c.At.Nanosecond()
			v["id"] = c.ID
		}
		emit(v)
	}
}
