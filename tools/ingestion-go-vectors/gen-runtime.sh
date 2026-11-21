#!/usr/bin/env bash
# Regenerates server/src/test/resources/ingestion/go-runtime-vectors.jsonl.gz, the Go platform's own
# answers for the pure rules of the runtime API (runtime.go: contract versions, liveness, the fair
# share; report.go: the clock-skew clamp; failures.go: StripNUL; kinds.go: CarriedKinds;
# runtimeapi/api.go: knownBuiltins and the 426's words; wire.go: the lease as leaseFor writes it),
# which IngestionRuntimeGoVectorsTest holds this port to (docs/spec/ingestion.md §12.9,
# docs/go-mirror/2026-11-21-ingestion.md "Slice 5a").
#
#   tools/ingestion-go-vectors/gen-runtime.sh [path to flowcatalyst-go]   (default ../flowcatalyst-go)
#
# As gen.sh does, the model files are copied read-only into a scratch module; of runtime.go,
# report.go, failures.go, kinds.go and runtimeapi/api.go only the named declarations are taken,
# word for word (they sit beside database code that cannot be compiled outside the module).
# Nothing in the Go checkout is changed. Needs Go 1.27.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
GO_REPO="$(cd "${1:-$ROOT/../flowcatalyst-go}" && pwd)"
ING="$GO_REPO/internal/platform/ingestion"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/ingrtvec.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/ing" "$WORK/cmd"
printf 'module ingvec\n\ngo 1.27\n' > "$WORK/go.mod"
cp "$ING"/{definition,source,split,target,wire,validate,sourceguard,configref}.go "$WORK/ing/"
cp "$GO_REPO/internal/netguard/netguard.go" "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/^package netguard/package ingestion/m; s/var Default = FromEnv\(\)\n//; s/var Internal = FromEnv\(\)\n//' "$WORK/ing/netguard_copy.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/flowcatalyst-go\/internal\/netguard"\n//; s/netguard\.//g' "$WORK/ing/sourceguard.go"
perl -0 -i -pe 's/\n\t"github.com\/flowcatalyst\/go-sdk\/usecase"\n//; s/\/\/ Err is nil.*?\n}\n//s' "$WORK/ing/validate.go"

# One top-level declaration of a file, with the comment above it: `func NAME`, `type NAME`,
# `const NAME` or a `const (` block whose first line names NAME.
decl() {
  perl -0 -ne 'if (/((?:^\/\/[^\n]*\n)*^const '"$2"' = [^\n]*\n)/ms) { print "$1\n" } elsif (/((?:^\/\/[^\n]*\n)*^(?:func|type|const) (?:\(\n\t)?'"$2"'\b.*?^[)}]\n)/ms) { print "$1\n" } else { die "no '"$2"' in '"$1"'\n" }' "$1"
}
{
  printf 'package ingestion\n\nimport (\n\t"encoding/json"\n\t"fmt"\n\t"net/http"\n\t"slices"\n\t"strings"\n\t"time"\n)\n\n'
  printf 'var _ = json.Valid\nvar _ = fmt.Sprintf\nvar _ = http.StatusOK\nvar _ = slices.Contains[[]string]\nvar _ = strings.Contains\nvar _ = time.Now\n\n'
  decl "$ING/runtime.go" ContractVersion
  decl "$ING/runtime.go" SupportedContract
  decl "$ING/runtime.go" liveAt
  decl "$ING/runtime.go" FairShare
  decl "$ING/report.go" ClockSkew
  decl "$ING/report.go" clampFuture
  decl "$ING/failures.go" StripNUL
  decl "$ING/kinds.go" RuntimeKind
  decl "$ING/kinds.go" BaselineBuiltInKinds
  decl "$ING/kinds.go" CarriedKinds
  # runtimeapi's own: written against package ingestion's names.
  decl "$ING/runtimeapi/api.go" contractError | sed 's/ingestion\.//g'
  for m in Error GetStatus; do perl -0 -ne 'print "$1\n" if /(^func \(e \*contractError\) '"$m"'\(\)[^\n]*\n)/ms' "$ING/runtimeapi/api.go"; done
  decl "$ING/runtimeapi/api.go" unsupportedContract | sed 's/ingestion\.//g'
  decl "$ING/runtimeapi/api.go" knownBuiltins | sed 's/ingestion\.//g'
  printf '// Exported for the generator.\nfunc LiveAt(a time.Time, l *time.Time, n time.Time, d time.Duration) bool { return liveAt(a, l, n, d) }\n'
  printf 'func ClampFuture(t, now time.Time) time.Time { return clampFuture(t, now) }\n'
  printf 'func KnownBuiltins(d []string) []string { return knownBuiltins(d) }\n'
  printf 'func UnsupportedContractMessage(v int) string { return unsupportedContract(v).Message }\n'
} > "$WORK/ing/runtime_extract.go"
cp "$HERE/runtime/main.go" "$WORK/cmd/main.go"
(cd "$WORK" && go vet ./... && go run ./cmd) | gzip -9 > "$ROOT/server/src/test/resources/ingestion/go-runtime-vectors.jsonl.gz"
echo "wrote server/src/test/resources/ingestion/go-runtime-vectors.jsonl.gz from $(git -C "$GO_REPO" rev-parse --short HEAD)"
