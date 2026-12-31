#!/usr/bin/env bash
# Scans pushed images by digest, so what is scanned is exactly what is signed
# and deployed:
#   - Trivy (vulnerabilities in OS packages and in the jars). THE GATE: a
#     CRITICAL vulnerability with a fix available in an OS package fails the
#     scan. Everything else is reported only.
#   - Syft: an SPDX SBOM per image.
#   - OSV-Scanner on that SBOM: the Clojure/Java dependencies baked into the
#     uberjars (Dependabot can't read deps.edn). Report only.
#
#   TRIVY_IMAGE=... SYFT_IMAGE=... OSV_SCANNER=module@version \
#     deploy/ci/scan-images.sh OUTDIR NAME=REF@sha256:... [NAME=REF...]
#
# Writes OUTDIR/NAME.trivy.json, NAME.spdx.json, NAME.osv.json and
# OUTDIR/summary.md; prints a one-line summary. Exits 1 if the gate fails.
# Registry credentials come from the Docker CLI config (docker login).
set -euo pipefail
out=$(mkdir -p "$1" && cd "$1" && pwd); shift
: "${TRIVY_IMAGE:?}" "${SYFT_IMAGE:?}"
cfg=${DOCKER_CONFIG:-$HOME/.docker}/config.json

trivy() {
  docker run --rm -v "$cfg:/root/.docker/config.json:ro" -v behave-trivy-cache:/root/.cache \
    -v "$out:/out" "$TRIVY_IMAGE" "$@"
}
syft() {
  docker run --rm -v "$cfg:/config/config.json:ro" -e DOCKER_CONFIG=/config \
    -v "$out:/out" "$SYFT_IMAGE" "$@"
}

# Fixable CRITICAL vulnerabilities in OS packages (the gate).
gate_count() {
  jq '[.Results[]? | select(.Class == "os-pkgs") | .Vulnerabilities[]?
       | select(.Severity == "CRITICAL" and (.FixedVersion // "") != "")] | length' "$1"
}
# "C critical, H high, M medium" over every finding.
severity_counts() {
  jq -r '[.Results[]?.Vulnerabilities[]?.Severity] as $s
         | def n($x): $s | map(select(. == $x)) | length;
         "\(n("CRITICAL")) critical, \(n("HIGH")) high, \(n("MEDIUM")) medium"' "$1"
}
osv_count() {
  jq '[.results[]?.packages[]?.vulnerabilities[]?] | length' "$1" 2>/dev/null || echo "?"
}

failed=0 line=()
printf '| Image | Trivy (all) | Gate: fixable critical OS | Java/Clojure deps (OSV) | SBOM packages |\n|---|---|---|---|---|\n' > "$out/summary.md"
for arg in "$@"; do
  name=${arg%%=*} ref=${arg#*=}
  echo "== $name: $ref" >&2
  trivy image --quiet --scanners vuln --pkg-types os,library --format json \
    --output "/out/$name.trivy.json" "$ref"
  syft scan --quiet "registry:$ref" -o "spdx-json=/out/$name.spdx.json"
  # OSV-Scanner exits 1 when it finds something; only a crash is an error.
  if [[ -n ${OSV_SCANNER:-} ]]; then
    go run "$OSV_SCANNER" scan source --format json -L "$out/$name.spdx.json" \
      > "$out/$name.osv.json" 2> "$out/$name.osv.log" || (($? == 1)) || echo '{}' > "$out/$name.osv.json"
  else
    echo '{}' > "$out/$name.osv.json"
  fi
  gate=$(gate_count "$out/$name.trivy.json")
  counts=$(severity_counts "$out/$name.trivy.json")
  osv=$(osv_count "$out/$name.osv.json")
  pkgs=$(jq '.packages | length' "$out/$name.spdx.json")
  ((gate == 0)) || failed=1
  printf '| %s | %s | %s | %s | %s |\n' "$name" "$counts" "$gate" "$osv" "$pkgs" >> "$out/summary.md"
  line+=("$name: $counts, gate $gate, osv $osv")
done
summary=$(printf '%s; ' "${line[@]}")
echo "${summary%; }"
exit "$failed"
