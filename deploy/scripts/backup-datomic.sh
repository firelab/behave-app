#!/usr/bin/env bash
# Writes a pg_dump (custom format) of Datomic's SQL storage, the same format
# as the repo's `bb dump` task produces on the VMs.
# Usage: deploy/scripts/backup-datomic.sh OUTPUT.dump
set -euo pipefail
out=${1:?usage: $0 OUTPUT.dump}
cd "$(dirname "$0")/.."
docker compose exec -T postgres pg_dump -U postgres -d datomic -Fc > "$out"
echo "wrote $out ($(wc -c < "$out") bytes)"
