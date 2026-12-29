#!/usr/bin/env bash
# Runs the Datomic transactor (default) or console against SQL storage in
# Postgres. Settings come from the environment; the password may come from
# DATOMIC_SQL_PASSWORD_FILE (a Docker secret) instead.
set -euo pipefail

if [[ -n "${DATOMIC_SQL_PASSWORD_FILE:-}" ]]; then
  DATOMIC_SQL_PASSWORD=$(cat "$DATOMIC_SQL_PASSWORD_FILE")
fi
: "${DATOMIC_SQL_PASSWORD:?DATOMIC_SQL_PASSWORD (or _FILE) is required}"
sql_host=${DATOMIC_SQL_HOST:-postgres}
sql_url="jdbc:postgresql://${sql_host}:5432/datomic"

case "${1:-transactor}" in
  transactor)
    props=/var/lib/datomic/transactor.properties
    # ping-concurrency: by default the health check's thread pool is sized from
    # the CPU count, and with 5 or fewer the transactor refuses to start
    # ("Insufficient configured threads: required=3 < max=3").
    cat > "$props" <<EOF
protocol=sql
host=0.0.0.0
alt-host=${DATOMIC_ALT_HOST:-datomic-transactor}
port=4334
sql-url=${sql_url}
sql-user=datomic
sql-password=${DATOMIC_SQL_PASSWORD}
sql-driver-class=org.postgresql.Driver
ping-host=0.0.0.0
ping-port=9999
ping-concurrency=8
data-dir=/var/lib/datomic/data
log-dir=/var/lib/datomic/log
memory-index-threshold=32m
memory-index-max=${DATOMIC_MEMORY_INDEX_MAX:-256m}
object-cache-max=${DATOMIC_OBJECT_CACHE_MAX:-128m}
EOF
    chmod 600 "$props"
    exec bin/transactor "${DATOMIC_XMX:--Xmx1g}" "${DATOMIC_XMS:--Xms1g}" "$props"
    ;;
  console)
    # `datomic.console -p PORT ALIAS URI`; the URI (with password) is passed
    # on the command line, as bin/console requires.
    exec bin/console -p 8080 behave \
      "datomic:sql://?${sql_url}?user=datomic&password=${DATOMIC_SQL_PASSWORD}"
    ;;
  *)
    exec "$@"
    ;;
esac
