#!/usr/bin/env bash
# Replaces Datomic's SQL storage (table datomic_kvs in the compose database
# "datomic") with data from one of:
#   - a whole-server pg_dumpall file (e.g. prod-YYYY-MM-DD.sql from the VM):
#     only the database that holds datomic_kvs is restored. Roles, other
#     databases, CREATE/ALTER DATABASE, ownership and grants are skipped, so
#     nothing clashes with this Postgres's own superuser and roles;
#   - a custom-format pg_dump of the datomic database (`bb dump`, *.dump);
#   - a plain pg_dump of it (`bb dump-sql`, other *.sql).
# The file is streamed from the host into the postgres container; it is never
# copied into an image or a volume.
#
# Usage: deploy/scripts/restore-datomic.sh [--db SOURCE_DB] PATH
#   --db  pg_dumpall only: the source database to take (default: the one
#         database whose dump creates datomic_kvs).
#
# Stops everything that talks to Datomic, drops and restores datomic_kvs,
# then starts the transactor and the CMS again. The CMS applies any pending
# migrations on start-up. A *.dump is restored in one transaction: if it
# fails, the database is as it was.
set -euo pipefail
usage="usage: $0 [--db SOURCE_DB] PATH"
source_db=
if [[ "${1:-}" == "--db" ]]; then source_db=${2:?$usage}; shift 2; fi
dump=${1:?$usage}
[[ -r "$dump" ]] || { echo "cannot read $dump" >&2; exit 1; }
cd "$(dirname "$0")/.."

# Prints the names of databases in a pg_dumpall file that create datomic_kvs.
datomic_dbs() {
  awk '
    copying             { if ($0 == "\\.") copying = 0; next }
    /^COPY /            { copying = 1; next }
    /^-- Database ".+" dump$/ { db = $0; sub(/^-- Database "/, "", db); sub(/" dump$/, "", db) }
    /^CREATE TABLE (public\.)?datomic_kvs[ (]/ { print db }
  ' "$1" | sort -u
}

# Prints the body of one database's dump from a pg_dumpall file: everything
# after its \connect, minus ownership, grants and \restrict lines.
extract_db() {
  awk -v want="$2" '
    copying             { print; if ($0 == "\\.") copying = 0; next }
    /^-- Database ".+" dump$/ {
      cur = $0; sub(/^-- Database "/, "", cur); sub(/" dump$/, "", cur)
      inside = (cur == want); connected = 0; next }
    /^-- PostgreSQL database cluster dump complete/ { inside = 0 }
    !inside             { next }
    !connected          { if ($0 ~ /^\\connect /) connected = 1; next }
    /^COPY /            { copying = 1; print; next }
    /^\\(restrict|unrestrict) / { next }
    /^ALTER .* OWNER TO / { next }
    /^(GRANT|REVOKE) /  { next }
    { print }
  ' "$1"
}

# Runs SQL from stdin in the compose "datomic" database as role datomic, so
# restored objects are owned by it.
psql_as_datomic() {
  docker compose exec -T postgres psql -q -v ON_ERROR_STOP=1 -U postgres -d datomic \
    -c 'SET ROLE datomic' -f -
}

mode=pg_restore
if head -c 4096 "$dump" | grep -q 'PostgreSQL database cluster dump'; then
  mode=dumpall
  if [[ -z "$source_db" ]]; then
    found=$(datomic_dbs "$dump")
    if [[ $(printf '%s' "$found" | grep -c .) -ne 1 ]]; then
      echo "expected exactly one database with datomic_kvs, found: ${found:-none}" >&2
      echo "pick one with --db" >&2
      exit 1
    fi
    source_db=$found
  fi
  echo "restoring database \"$source_db\" from whole-server dump $dump"
elif [[ "$dump" == *.sql ]]; then
  mode=sql
fi

# Behave doesn't use Datomic, so it can stay up.
if docker ps --format '{{.Names}}' | grep -E '^behave-(blue|green)-behave-cms-'; then
  echo "stop that CMS first: docker stop NAME" >&2
  exit 1
fi
# On a VM (COMPOSE_FILE=compose.data.yml) there is no CMS or console here.
services=$(docker compose --profile console config --services)
# --no-recreate: a failed deploy may have brought files with another Postgres
# or Datomic version; the restore must not switch to it.
docker compose up -d --wait --no-recreate postgres
if [[ $mode == pg_restore ]]; then
  docker compose exec -T postgres pg_restore --list < "$dump" | grep 'TABLE DATA.*datomic_kvs' > /dev/null ||
    { echo "$dump has no Datomic data in it" >&2; exit 1; }
fi
docker compose --profile console stop $(grep -xE 'behave-cms|datomic-console|datomic-transactor' <<< "$services")

psql() { docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -d datomic "$@"; }
[[ $mode == pg_restore ]] || psql -c 'DROP TABLE IF EXISTS datomic_kvs'

case $mode in
  dumpall)    extract_db "$dump" "$source_db" | psql_as_datomic ;;
  sql)        psql_as_datomic < "$dump" ;;
  pg_restore) docker compose exec -T postgres pg_restore -U postgres -d datomic \
                --clean --if-exists --single-transaction \
                --no-owner --role=datomic --exit-on-error < "$dump" ;;
esac

psql -c 'SELECT count(*) AS datomic_kvs_rows FROM datomic_kvs'
docker compose up -d --wait --no-recreate $(grep -xE 'behave-cms|datomic-transactor' <<< "$services")
