#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-vectors.jsonl.gz, the Go platform's own
# answers for the ingestion model that IngestionGoVectorsTest holds this port to
# (docs/spec/ingestion.md §6, docs/go-mirror/2026-11-21-ingestion.md).
#
#   tools/ingestion-go-vectors/gen.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# The Go package cannot be imported from outside its module (internal/), so the files the
# vectors need are copied into a scratch module, read-only, with the two imports that tie them
# to the rest of the repository cut (netguard is copied beside them; the usecase error of
# Problems.Err is dropped). Nothing in the Go checkout is changed. Needs Go 1.27 (net/url's
# strict colons and netip's parsing are the toolchain's).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
ING="$GO_REPO/internal/platform/ingestion"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingvec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/ing" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n' > "$WORK/go.mod"
cp "$ING"/{definition,source,split,target,wire,validate,sourceguard,configref}.go "$WORK/ing/"
cp "$GO_REPO/internal/netguard/netguard.go" "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/^package netguard/package ingestion/m; s/var Default = FromEnv\(\)\n//; s/var Internal = FromEnv\(\)\n//' "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/flowcatalyst-go\/internal\/netguard"\n//; s/netguard\.//g' "$WORK/ing/sourceguard.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/go-sdk\/usecase"\n//; s/\/\/ Err is nil.*?\n}\n//s' "$WORK/ing/validate.go"
{ echo 'package main'; echo; sed -n '/^type sourceCase struct/,/^func TestSourceKindsAreValid/p' "$ING/validate_test.go" | sed '$d'; } > "$WORK/cmd/cases.go"
cp "$HERE/cmd/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && go vet ./... && go run ./cmd) | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD)"
