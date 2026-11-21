#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-file-vectors.jsonl.gz, the Go platform's own
# answers for the definition file (file.go: ParseFiles, File.YAML, File's JSON form) that
# IngestionFileGoVectorsTest holds this port to (docs/spec/ingestion.md §9,
# docs/go-mirror/2026-11-21-ingestion.md "Slice 3").
#
#   tools/ingestion-go-vectors/gen-files.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# As gen.sh does, the Go files are copied read-only into a scratch module (file.go beside the
# model it reads), which needs go.yaml.in/yaml/v3 at the version the Go repository pins, taken
# from the local module cache (GOPROXY=off: nothing is downloaded). The writer corpus is every
# definition gen.sh's vectors record as parsing, read from
# server/src/test/resources/ingestion/go-vectors.jsonl.gz. Nothing in the Go checkout is changed.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
ING="$GO_REPO/internal/platform/ingestion"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingfilevec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

YAML_VERSION="$(awk '$1 == "go.yaml.in/yaml/v3" {print $2; exit}' "$GO_REPO/go.mod")"
mkdir -p "$WORK/ing" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n\nrequire go.yaml.in/yaml/v3 %s\n' "$YAML_VERSION" > "$WORK/go.mod"
grep "^go.yaml.in/yaml/v3 $YAML_VERSION" "$GO_REPO/go.sum" > "$WORK/go.sum"
cp "$ING"/{definition,source,split,target,wire,validate,sourceguard,configref,file}.go "$WORK/ing/"
cp "$GO_REPO/internal/netguard/netguard.go" "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/^package netguard/package ingestion/m; s/var Default = FromEnv\(\)\n//; s/var Internal = FromEnv\(\)\n//' "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/flowcatalyst-go\/internal\/netguard"\n//; s/netguard\.//g' "$WORK/ing/sourceguard.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/go-sdk\/usecase"\n//; s/\/\/ Err is nil.*?\n}\n//s' "$WORK/ing/validate.go"
cp "$HERE/files/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && GOPROXY=off GOFLAGS=-mod=mod GONOSUMDB='*' GOSUMDB=off go vet ./... \
  && GOPROXY=off GOFLAGS=-mod=mod GOSUMDB=off go run ./cmd "$ROOT/server/src/test/resources/ingestion/go-vectors.jsonl.gz") \
  | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-file-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-file-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD) with yaml/v3 $YAML_VERSION"
