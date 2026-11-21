// Command main writes the Go platform's answers for the runtime API's pure rules as JSON lines
// (gen-runtime.sh), one object per case with a "t" naming the rule.
package main

import (
	"bufio"
	"encoding/json"
	"os"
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

	for v := -3; v <= 6; v++ {
		emit(map[string]any{"t": "contract", "v": v, "ok": ing.SupportedContract(v), "message": ing.UnsupportedContractMessage(v)})
	}

	for polled := 0; polled <= 40; polled++ {
		for runtimes := -1; runtimes <= 12; runtimes++ {
			emit(map[string]any{"t": "fairshare", "polled": polled, "runtimes": runtimes, "share": ing.FairShare(polled, runtimes)})
		}
	}

	// Liveness: a runtime last seen at now+seen, gone at now+left (absent: never), under a lease.
	now := time.Date(2031, 6, 1, 12, 0, 0, 0, time.UTC)
	offsets := []time.Duration{-11 * time.Minute, -10 * time.Minute, -5*time.Minute - time.Microsecond, -5 * time.Minute,
		-4 * time.Minute, -3*time.Minute - time.Microsecond, -3 * time.Minute, -3*time.Minute + time.Microsecond,
		-2*time.Minute - time.Microsecond, -2 * time.Minute, -2*time.Minute + time.Microsecond, -time.Minute, -time.Microsecond, 0,
		time.Microsecond, time.Minute}
	for _, lease := range []time.Duration{2 * time.Minute, 3 * time.Minute, 5 * time.Minute} {
		for _, seen := range offsets {
			emit(map[string]any{"t": "live", "lease": lease.Microseconds(), "seen": seen.Microseconds(),
				"live": ing.LiveAt(now.Add(seen), nil, now, lease)})
			for _, left := range offsets {
				l := now.Add(left)
				emit(map[string]any{"t": "live", "lease": lease.Microseconds(), "seen": seen.Microseconds(), "left": left.Microseconds(),
					"live": ing.LiveAt(now.Add(seen), &l, now, lease)})
			}
		}
	}

	for _, d := range []time.Duration{-time.Hour, -time.Second, 0, time.Microsecond, time.Minute, 5*time.Minute - time.Microsecond,
		5 * time.Minute, 5*time.Minute + time.Microsecond, 6 * time.Minute, 48 * time.Hour} {
		emit(map[string]any{"t": "clamp", "ahead": d.Microseconds(), "at": ing.ClampFuture(now.Add(d), now).Sub(now).Microseconds()})
	}

	for _, s := range []string{"", "plain", "a\x00b", "\x00", "\x00\x00x\x00", "é\x00ü", "line\nbreak\x00"} {
		emit(map[string]any{"t": "nul", "in": s, "out": ing.StripNUL(s)})
	}

	declared := [][]string{nil, {}, {"sqs"}, {"sqs", "ftp"}, {"custom"}, {"SQS"}, {"sftp", "sftp", "s3"},
		{"http", "sftp", "s3", "sqs", "rabbitmq", "database-poll", "api-poll", "custom"}, {"", "mix", "camel-route"}}
	for _, d := range declared {
		emit(map[string]any{"t": "builtins", "in": d, "nil": d == nil, "out": ing.KnownBuiltins(d), "outNil": ing.KnownBuiltins(d) == nil})
	}

	reported := [][]string{nil, {"mix"}, {"mix", "camel-route"}, {"sqs"}, {"sqs", "mix"}, {"custom"}, {""}, {"mix", "mix"},
		{"http", "sftp"}, {"SFTP"}, {"webiq", "s3", "custom"}}
	for _, r := range reported {
		kinds := make([]ing.RuntimeKind, 0, len(r))
		for _, k := range r {
			kinds = append(kinds, ing.RuntimeKind{Kind: k})
		}
		for _, d := range declared {
			emit(map[string]any{"t": "carried", "reported": r, "builtin": d, "builtinNil": d == nil, "carried": ing.CarriedKinds(kinds, d)})
		}
	}

	for _, secs := range []int64{120, 121, 150, 179, 180, 181, 240, 300, 599, 600, 3599, 3600, 3601, 3660, 3661, 86400, 90061} {
		d := time.Duration(secs) * time.Second
		emit(map[string]any{"t": "leaseFor", "secs": secs, "text": ing.Duration(d).String()})
	}
}
