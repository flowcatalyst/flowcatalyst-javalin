#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-records-vectors.jsonl.gz, the Go platform's own
# answers for the pure rules of the runtime's jobs call: what a record must be to become a job or an
# event (runtimeapi/jobs.go `item`'s checks, `tooLong`), the event's data (runtimeapi/events.go
# `eventData`, `isJSONContentType`, encoding/json's `Valid`) and its deduplication id
# (`eventDedupID`), which IngestionRecordsGoVectorsTest holds this port to (docs/spec/ingestion.md
# §13.5, docs/go-mirror/2026-11-21-ingestion.md "Slice 5b").
#
#   tools/ingestion-go-vectors/gen-records.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# The named declarations are taken word for word from the Go checkout into a scratch module; of
# `item` only its switch of refusals is taken (its result type is the SDK's batch item, which cannot
# be compiled outside the module), each `return sdk.BatchItem{}, X` becoming `return X`. Nothing in
# the Go checkout is changed. Needs Go 1.27.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
API="$GO_REPO/internal/platform/ingestion/runtimeapi"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingrecvec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/rec" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n' > "$WORK/go.mod"
decl() {
  perl -0 -ne 'if (/((?:^\/\/[^\n]*\n)*^(?:func|type|const) (?:\(\n\t)?'"$2"'\b.*?^[)}]\n)/ms) { print "$1\n" } else { die "no '"$2"' in '"$1"'\n" }' "$1"
}
{
  printf 'package rec\n\nimport (\n\t"encoding/json"\n\t"fmt"\n\t"mime"\n\t"strings"\n\t"unicode/utf8"\n)\n\n'
  decl "$API/dto.go" JobRecord
  decl "$API/jobs.go" maxContentType
  decl "$API/jobs.go" tooLong
  perl -0 -ne 'print "$1\n" if /(^func tooLongPtr[^\n]*\n)/ms' "$API/jobs.go"
  # item's switch of refusals, as a function of the record.
  printf 'func Problem(rec JobRecord) string {\n'
  perl -0 -ne 'if (/^func \(t \*jobTarget\) item[^\n]*\n(\tswitch \{\n.*?\n\t\}\n)/ms) { my $s = $1; $s =~ s/return sdk\.BatchItem\{\}, /return /g; print $s } else { die "no item switch\n" }' "$API/jobs.go"
  printf '\treturn ""\n}\n\n'
  decl "$API/events.go" eventDedupID
  decl "$API/events.go" eventData
  decl "$API/events.go" isJSONContentType
  printf '// Exported for the generator.\nfunc EventData(rec JobRecord, wrap bool) (json.RawMessage, string) { return eventData(rec, wrap) }\n'
  printf 'func IsJSON(ct string) bool { return isJSONContentType(ct) }\nfunc DedupID(i, e string) string { return eventDedupID(i, e) }\n'
  printf 'var _ = fmt.Sprintf\nvar _ = utf8.RuneCountInString\n'
} > "$WORK/rec/records_extract.go"
cp "$HERE/records/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && gofmt -l . >&2 && go vet ./... && go run ./cmd) | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-records-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-records-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD)"
