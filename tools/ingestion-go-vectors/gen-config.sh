#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-config-vectors.jsonl.gz, the Go platform's
# own answers for a definition read against its config entry (config.go: ApplyConfig, the
# effective definition) and for the check of an extension's settings against the fields a
# runtime reports (config_schema.go: CheckSettings, the patterns read as RE2), which
# IngestionConfigGoVectorsTest holds this port to (docs/spec/ingestion.md §12,
# docs/go-mirror/2026-11-21-ingestion.md "Slice 4").
#
#   tools/ingestion-go-vectors/gen-config.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# As gen.sh does, the Go files are copied read-only into a scratch module; of config.go only
# the pure part is taken (everything before Repository.Resolve), of config_schema.go everything
# but Repository.SchemaOf. The corpus is built from every inline source gen.sh's vectors record
# as valid (server/src/test/resources/ingestion/go-vectors.jsonl.gz), mutated field by field.
# Nothing in the Go checkout is changed. Needs Go 1.27.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
ING="$GO_REPO/internal/platform/ingestion"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingcfgvec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/ing" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n' > "$WORK/go.mod"
cp "$ING"/{definition,source,split,target,wire,validate,sourceguard,configref}.go "$WORK/ing/"
cp "$GO_REPO/internal/netguard/netguard.go" "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/^package netguard/package ingestion/m; s/var Default = FromEnv\(\)\n//; s/var Internal = FromEnv\(\)\n//' "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/flowcatalyst-go\/internal\/netguard"\n//; s/netguard\.//g' "$WORK/ing/sourceguard.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/go-sdk\/usecase"\n//; s/\/\/ Err is nil.*?\n}\n//s' "$WORK/ing/validate.go"
# config.go: the pure part, up to Repository.Resolve.
perl -0 -pe 's/\n\/\/ Resolve reads the entry.*\z/\n/s; s/import \(.*?\n\)\n/import (\n\t"encoding\/json"\n\t"errors"\n\t"maps"\n\t"strings"\n\t"time"\n)\n/s' \
  "$ING/config.go" > "$WORK/ing/config.go"
# config_schema.go: everything but Repository.SchemaOf.
perl -0 -pe 's/\n\/\/ SchemaOf is the schema.*\z/\n/s; s/\n\t"context"//' "$ING/config_schema.go" > "$WORK/ing/config_schema.go"
# deref is repository.go's, which is not copied.
printf 'package ingestion\n\nfunc deref(s *string) string {\n\tif s == nil {\n\t\treturn ""\n\t}\n\treturn *s\n}\n' > "$WORK/ing/deref.go"
cp "$HERE/config/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && go vet ./... && go run ./cmd "$ROOT/server/src/test/resources/ingestion/go-vectors.jsonl.gz") \
  | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-config-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-config-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD)"
