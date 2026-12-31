#!/usr/bin/env bash
# Builds the server images that docker-compose.yml needs and pushes them.
# Used by .github/workflows/server-images.yml.
#
#   IMAGE_PREFIX=ghcr.io/firelab/behave-app GIT_SHA=<40-hex commit> OUT=DIR \
#     [PLATFORM=linux/amd64] [IMAGES="behave behave-cms datomic"] \
#     [PUSH=false] deploy/ci/build-images.sh [CONTEXT]
#
# CONTEXT is a checkout of the repository (default: this one). PUSH=false
# only checks that the images build. Otherwise pushes
# IMAGE_PREFIX/NAME:sha-GIT_SHA (deploys look images up by this tag, then
# use only the digest) and writes OUT/digests.json:
#   {"behave": "sha256:...", "behave-cms": "sha256:...", "datomic": "sha256:..."}
# No provenance or SBOM attestations from buildx: the workflow adds its own
# (cosign, actions/attest-build-provenance), so each digest is one manifest.
set -euo pipefail
PUSH=${PUSH:-true}
[[ $PUSH == true ]] || IMAGE_PREFIX=${IMAGE_PREFIX:-build-check}
: "${IMAGE_PREFIX:?}" "${GIT_SHA:?}" "${OUT:?}"
PLATFORM=${PLATFORM:-linux/amd64}
IMAGES=${IMAGES:-behave behave-cms datomic}
ctx=${1:-$(git rev-parse --show-toplevel)}
[[ $GIT_SHA =~ ^[0-9a-f]{40}$ ]] || { echo "GIT_SHA must be a full commit SHA" >&2; exit 2; }
mkdir -p "$OUT"

# build NAME DOCKERFILE CONTEXT [TARGET]
build() {
  local name=$1 file=$2 dir=$3 target=${4:-}
  local args=(-t "$IMAGE_PREFIX/$name:sha-$GIT_SHA" --output "type=image,push=$PUSH")
  [[ -z $target ]] || args+=(--target "$target")
  echo "== $name ($PLATFORM)"
  docker buildx build --platform "$PLATFORM" --provenance=false --sbom=false \
    -f "$file" --build-arg GIT_SHA="${GIT_SHA:0:12}" \
    --label org.opencontainers.image.source="${SOURCE_URL:-https://github.com/firelab/behave-app}" \
    --label org.opencontainers.image.revision="$GIT_SHA" \
    "${args[@]}" --metadata-file "$OUT/$name.metadata.json" "$dir"
}

for name in $IMAGES; do
  case $name in
    behave | behave-cms) build "$name" "$ctx/deploy/app.Dockerfile" "$ctx" "$name" ;;
    datomic) build datomic "$ctx/deploy/datomic/Dockerfile" "$ctx/deploy/datomic" ;;
    *) echo "unknown image: $name" >&2; exit 2 ;;
  esac
done

[[ $PUSH == true ]] || exit 0

# One object from the per-image metadata files.
for name in $IMAGES; do
  jq --arg n "$name" '{($n): .["containerimage.digest"]}' "$OUT/$name.metadata.json"
done | jq -s 'add' > "$OUT/digests.json"
jq -e 'all(.[]; test("^sha256:[0-9a-f]{64}$"))' "$OUT/digests.json" > /dev/null
cat "$OUT/digests.json"
