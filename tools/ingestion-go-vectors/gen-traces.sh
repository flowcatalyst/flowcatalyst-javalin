#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-trace-vectors.jsonl.gz, the Go platform's own
# answers for the pure rules of ingestion traces: what a reader without view-bodies sees of a record
# (trace.go WithholdTraceDetail with httptrace.OutboundSummary and urlPathOnly), how a runtime's
# record is stored (runtimeapi/traces.go traceRecordAt, traceRecordID's pattern, newTraceRecord,
# traceData, cleanText, cutRunes, the rate limiter) and how a trace-log read's query is read
# (api/trace.go parseTraceTime, encodeTraceCursor, decodeTraceCursor), which IngestionTraceGoVectorsTest
# holds this port to (docs/spec/ingestion.md §14.8, docs/go-mirror/2026-11-21-ingestion.md "Slice 6").
#
#   tools/ingestion-go-vectors/gen-traces.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# trace.go, envutil.go and httptrace.go are copied whole into a scratch module; of runtimeapi/traces.go,
# runtimeapi/dto.go and api/trace.go only the named declarations are taken, word for word, with the
# package prefix `ingestion.` dropped, the platform's id generator replaced by a fixed text and
# `usecase.Validation` by a stub that keeps its code. Nothing in the Go checkout is changed. Needs Go 1.27.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
ING="$GO_REPO/internal/platform/ingestion"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingtrvec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/ing" "$WORK/envutil" "$WORK/httptrace" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n' > "$WORK/go.mod"
cp "$GO_REPO/internal/envutil/envutil.go" "$WORK/envutil/"
cp "$GO_REPO/internal/platform/shared/httptrace/httptrace.go" "$WORK/httptrace/"
cp "$ING/trace.go" "$WORK/ing/"
perl -0 -i -pe 's#github.com/flowcatalyst/flowcatalyst-go/internal/envutil#ingvec/envutil#; s#github.com/flowcatalyst/flowcatalyst-go/internal/platform/shared/httptrace#ingvec/httptrace#' "$WORK/ing/trace.go"

decl() {
  perl -0 -ne 'if (/((?:^\/\/[^\n]*\n)*^var '"$2"' = [^\n]*\n)/ms) { print "$1\n" } elsif (/((?:^\/\/[^\n]*\n)*^(?:func|type|const) '"$2"'\b.*?^[)}]\n)/ms) { print "$1\n" } else { die "no '"$2"' in '"$1"'\n" }' "$1"
}
{
  printf 'package ingestion\n\nimport (\n\t"bytes"\n\t"encoding/base64"\n\t"encoding/json"\n\t"errors"\n\t"regexp"\n\t"strconv"\n\t"strings"\n\t"sync"\n\t"time"\n\t"unicode/utf8"\n)\n\n'
  printf 'var _ = bytes.TrimSpace\nvar _ = base64.RawURLEncoding\nvar _ = regexp.MustCompile\nvar _ = strconv.Itoa\nvar _ = strings.Cut\nvar _ = sync.Mutex{}\nvar _ = utf8.RuneLen\n\n'
  printf '// The stub of usecase.Validation: the code is what is compared.\ntype codeError struct{ Code, Message string }\n\nfunc (e *codeError) Error() string { return e.Code + ": " + e.Message }\n\nfunc validation(code, message string) error { return &codeError{code, message} }\n\nvar _ = errors.New\n\n'
  printf 'const traceIDPrefix = "itr"\n\n'
  decl "$ING/runtimeapi/dto.go" IngestionTraceRecord
  decl "$ING/runtimeapi/traces.go" traceRecordAt | sed 's/ingestion\.//g'
  decl "$ING/runtimeapi/traces.go" traceRecordIDPattern
  decl "$ING/runtimeapi/traces.go" traceRecordID | sed 's/tsid\.GenerateWithPrefix(traceIDPrefix)/traceIDPrefix + "_FRESH"/'
  decl "$ING/runtimeapi/traces.go" newTraceRecord | sed 's/ingestion\.//g'
  decl "$ING/runtimeapi/traces.go" traceData
  decl "$ING/runtimeapi/traces.go" cleanText
  decl "$ING/runtimeapi/traces.go" cutRunes
  decl "$ING/runtimeapi/traces.go" traceRateLimiter
  decl "$ING/runtimeapi/traces.go" traceBucket
  perl -0 -ne 'if (/((?:^\/\/[^\n]*\n)*^func \(l \*traceRateLimiter\) take\b.*?^}\n)/ms) { print "$1\n" } else { die "no take\n" }' "$ING/runtimeapi/traces.go" | sed 's/ingestion\.//g'
  decl "$ING/api/trace.go" parseTraceTime | sed 's/usecase\.Validation/validation/'
  decl "$ING/api/trace.go" encodeTraceCursor | sed 's/ingestion\.//g'
  decl "$ING/api/trace.go" decodeTraceCursor | sed 's/ingestion\.//g; s/usecase\.Validation/validation/g'
  printf '// Exported for the generator.\nfunc RecordAt(ms int64, now time.Time) (time.Time, bool) { return traceRecordAt(ms, now) }\n'
  printf 'func RecordID(id string) string { return traceRecordID(id) }\n'
  printf 'func NewRecord(rt string, r IngestionTraceRecord, at, now time.Time) TraceLogRecord { return newTraceRecord(rt, r, at, now) }\n'
  printf 'func Data(raw json.RawMessage, max int) []byte { return traceData(raw, max) }\n'
  printf 'func Clean(s string, n int) string { return cutRunes(cleanText(s), n) }\n'
  printf 'type Limiter struct{ l traceRateLimiter }\n\nfunc (x *Limiter) Take(id string, n int, now time.Time) int { return x.l.take(id, n, now) }\n'
  printf 'func ParseTime(name, v string) (*time.Time, error) { return parseTraceTime(name, v) }\n'
  printf 'func Encode(c TraceCursor) string { return encodeTraceCursor(c) }\n'
  printf 'func Decode(v string) (*TraceCursor, error) { return decodeTraceCursor(v) }\n'
} > "$WORK/ing/traces_extract.go"
cp "$HERE/traces/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && go vet ./... && go run ./cmd) | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-trace-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-trace-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD)"
