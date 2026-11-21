// Command main writes the Go platform's answers for the jobs call's pure rules as JSON lines
// (gen-records.sh), one object per case with a "t" naming the rule.
package main

import (
	"bufio"
	"encoding/json"
	"os"
	"strings"

	rec "ingvec/rec"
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

func ptr(s string) *string { return &s }

func main() {
	defer out.Flush()

	// Content types: the cases where mime.ParseMediaType and its fallback could differ.
	types := []string{"", " ", "\t", "application/json", "Application/JSON", "application/json; charset=utf-8",
		" application/json ;x", "application/json;", ";application/json", "application/vnd.acme+json", "application/vnd+JSON",
		"text/plain", "application/jsonx", "application/json extra", "application/ json", "application/json\t", "+json",
		"application/x-ndjson", "APPLICATION/PROBLEM+JSON;q=1", "application/problem+json; =bad", "application/json; charset",
		"application/json;;", "a/b+json ", "json", "application/xml", "text/csv", "applİcation/json", "application/\u212Aey+json",
		"application/json\u00a0", "\u00a0application/json", "application/ld+json;profile=\"x;y\"", "multipart/form-data; boundary=x"}
	for _, ct := range types {
		emit(map[string]any{"t": "isjson", "ct": ct, "json": rec.IsJSON(ct)})
	}

	deep := func(n int) string { return strings.Repeat("[", n) + strings.Repeat("]", n) }
	payloads := []string{"", " ", "{}", "[]", "{\"a\":  1}", "[1,2]", "1", "-0", "01", "-01", "1.", ".5", "1e400", "1E+2", "1e", "-",
		"+1", "0x1", strings.Repeat("9", 2000), "1." + strings.Repeat("0", 1500), "true", "tru", "truex", "null", "nulll", "false ",
		"\"x\"", "\"\\u00e9\"", "\"\\ud800\"", "\"\\uZZZZ\"", "\"\\U00e9\"", "\"\\x\"", "\"a\tb\"", "\"a\u0000b\"", "\"\u007f\"",
		"{\"a\":1,}", "[1,]", "{\"a\"}", "{1:2}", "{\"a\":1}{}", "{\"a\":1} ", "\n{\"a\":1}\r\n", "\u00a0{}", "\ufeff{}", "//c\n{}",
		"{'a':1}", "NaN", "Infinity", "{\"a\":1,\"a\":2}", "[\"\\/\"]", "\"\\\"\"", "not json", "<a>1</a>", "a,b\n1,2", "plain text",
		"{\"pad\":\"" + strings.Repeat("x", 3000) + "\"}", deep(500), deep(1000), deep(9999), deep(10000), deep(10001),
		"[" + deep(9999) + "]", strings.Repeat("{\"a\":", 10000) + "1" + strings.Repeat("}", 10000),
		strings.Repeat("{\"a\":", 10001) + "1" + strings.Repeat("}", 10001), "{\"a\":[1,{\"b\":null}],\"c\":\"<&>\u2028\"}",
		"[1 2]", "[1,,2]", "{\"a\" 1}", "{,}", "[", "]", "\"unterminated", "{\"a\":\"\\u0041\\u00\"}", "😀", "\"😀\"", "\"\u2028\""}
	cts := []string{"", "application/json", "text/plain", "application/xml", "application/vnd.acme+json; charset=utf-8", "text/csv"}
	for _, p := range payloads {
		for _, ct := range cts {
			for _, wrap := range []bool{false, true} {
				data, problem := rec.EventData(rec.JobRecord{Payload: p, PayloadContentType: ct}, wrap)
				v := map[string]any{"t": "eventdata", "payload": p, "ct": ct, "wrap": wrap, "problem": problem}
				if data != nil {
					v["data"] = string(data)
				}
				emit(v)
			}
		}
	}

	// A record's refusals: each field at its limit, one past it, in one- to four-byte characters,
	// and blank external ids of every kind of white space Go trims.
	chars := []string{"a", "é", "€", "😀"}
	type field struct {
		name string
		max  int
	}
	for _, f := range []field{{"payloadContentType", 100}, {"messageGroup", 200}, {"externalId", 100}, {"correlationId", 100}, {"subject", 500}} {
		for _, c := range chars {
			for _, n := range []int{0, 1, f.max - 1, f.max, f.max + 1} {
				r := rec.JobRecord{Payload: "p"}
				v := strings.Repeat(c, n)
				switch f.name {
				case "payloadContentType":
					r.PayloadContentType = v
				case "messageGroup":
					r.MessageGroup = ptr(v)
				case "externalId":
					r.ExternalID = ptr(v)
				case "correlationId":
					r.CorrelationID = ptr(v)
				case "subject":
					r.Subject = ptr(v)
				}
				emit(map[string]any{"t": "problem", "record": r, "problem": rec.Problem(r)})
			}
		}
	}
	for _, blank := range []string{"", " ", "\t", "\n", "\r", "\v", "\f", "\u00a0", "\u0085", "\u2003", "\u3000", "\u200b", "\ufeff", " x ", "x"} {
		r := rec.JobRecord{Payload: "p", ExternalID: ptr(blank)}
		emit(map[string]any{"t": "problem", "record": r, "problem": rec.Problem(r)})
	}
	// Several wrong at once: the first in Go's order is told.
	emit(map[string]any{"t": "problem", "record": rec.JobRecord{}, "problem": rec.Problem(rec.JobRecord{})})
	all := rec.JobRecord{Payload: "p", PayloadContentType: strings.Repeat("a", 101), MessageGroup: ptr(strings.Repeat("a", 201)),
		ExternalID: ptr(" "), CorrelationID: ptr(strings.Repeat("a", 101)), Subject: ptr(strings.Repeat("a", 501))}
	emit(map[string]any{"t": "problem", "record": all, "problem": rec.Problem(all)})
	for _, n := range []int{1, 2, 3, 4} {
		r := all
		switch n {
		case 1:
			r.PayloadContentType = ""
		case 2:
			r.PayloadContentType, r.MessageGroup = "", nil
		case 3:
			r.PayloadContentType, r.MessageGroup, r.ExternalID = "", nil, ptr(strings.Repeat("a", 101))
		case 4:
			r.PayloadContentType, r.MessageGroup, r.ExternalID, r.CorrelationID = "", nil, nil, nil
		}
		emit(map[string]any{"t": "problem", "record": r, "problem": rec.Problem(r)})
	}

	// Two wrong late in the order: the correlation id before the subject.
	late := rec.JobRecord{Payload: "p", CorrelationID: ptr(strings.Repeat("a", 101)), Subject: ptr(strings.Repeat("a", 501))}
	emit(map[string]any{"t": "problem", "record": late, "problem": rec.Problem(late)})
	group := rec.JobRecord{Payload: "p", MessageGroup: ptr(strings.Repeat("a", 201)), ExternalID: ptr(strings.Repeat("a", 101))}
	emit(map[string]any{"t": "problem", "record": group, "problem": rec.Problem(group)})

	for _, e := range []string{"k", "ext-1", "a:b", strings.Repeat("f", 64), "é😀"} {
		emit(map[string]any{"t": "dedup", "ingestion": "ing_000000000001", "external": e, "id": rec.DedupID("ing_000000000001", e)})
	}
}
