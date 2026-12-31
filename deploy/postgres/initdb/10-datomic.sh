#!/usr/bin/env bash
# Creates Datomic's SQL storage (role, database, datomic_kvs table) on first
# start of an empty data volume. Mirrors bases/datomic_store/sql/*.sql, with
# the password taken from the environment instead of the hard-coded one.
set -euo pipefail

if [[ -n "${DATOMIC_SQL_PASSWORD_FILE:-}" ]]; then
  DATOMIC_SQL_PASSWORD=$(cat "$DATOMIC_SQL_PASSWORD_FILE")
fi
: "${DATOMIC_SQL_PASSWORD:?DATOMIC_SQL_PASSWORD (or _FILE) is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
     -v pw="$DATOMIC_SQL_PASSWORD" <<'SQL'
CREATE ROLE datomic LOGIN PASSWORD :'pw';
CREATE DATABASE datomic OWNER datomic TEMPLATE template0 ENCODING 'UTF8';
SQL

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname datomic <<'SQL'
CREATE TABLE datomic_kvs
(
 id text NOT NULL,
 rev integer,
 map text,
 val bytea,
 CONSTRAINT pk_id PRIMARY KEY (id)
);
ALTER TABLE datomic_kvs OWNER TO datomic;
SQL
