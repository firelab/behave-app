#!/usr/bin/env bash
# Makes a copy of a Datomic backup with every CMS user removed from all of
# history, so a new environment starts without the old accounts, password
# hashes, login codes, recovery codes or trusted devices.
#
# Usage: deploy/scripts/scrub-users.sh [--admin EMAIL NAME] IN.dump OUT.dump
#
#   IN.dump   custom-format pg_dump of Datomic storage (backup-datomic.sh,
#             bb dump)
#   OUT.dump  the scrubbed copy, same format, for restore-datomic.sh
#   --admin   also add one super-admin with no password; they set one with
#             "Forgot password" on the CMS, which needs working email
#
# It runs in throwaway containers on a private network, so live databases
# are never touched and nothing is left behind. Steps:
#   1. restore IN into a fresh Postgres and transactor;
#   2. excise every :user/*, :trusted-device/* and :recovery-code/* attribute
#      (all values, all of history, the transaction log included), plus
#      references to users from other attributes, and wait until indexing has
#      applied it;
#   3. copy the database with Datomic's backup-db and restore-db into an
#      empty Postgres, and dump that to OUT. Excision leaves the old storage
#      segments in place and gc-storage doesn't remove them; the copy takes
#      only the segments the database still uses;
#   4. restore OUT into a fresh Postgres; check through Datomic that no old
#      user is left in the indexes, history or log, and check the raw
#      storage bytes for every old user value of 12 or more characters.
# It prints counts and attribute names, never values. The old values used
# for step 4 sit in a throwaway Docker volume, removed at the end.
#
# Env: IMAGE_TAG (CMS image tag, default dev), CMS_IMAGE, DATOMIC_IMAGE,
#      DATOMIC_DB_NAME (only if the backup holds more than one database).
set -euo pipefail

usage="usage: $0 [--admin EMAIL NAME] IN.dump OUT.dump"
admin=()
if [[ ${1:-} == --admin ]]; then admin=("${2:?$usage}" "${3:?$usage}"); shift 3; fi
in=${1:?$usage}
out=${2:?$usage}

die() { echo "scrub-users: $*" >&2; exit 1; }
[[ -r $in ]] || die "cannot read $in"
[[ -e $out ]] && die "$out exists: pick a new name"
[[ -d $(dirname "$out") ]] || die "no folder $(dirname "$out")"
umask 077

here=$(cd "$(dirname "$0")" && pwd)
deploy=$(dirname "$here")
pg_image=$(sed -nE 's/^ *image: (postgres:.*)$/\1/p' "$deploy/docker-compose.yml" | head -1)
cms_image=${CMS_IMAGE:-behave-docker-behave-cms:${IMAGE_TAG:-dev}}
datomic_image=${DATOMIC_IMAGE:-behave-docker-datomic:1.0.7745}
for image in "$cms_image" "$datomic_image"; do
  docker image inspect "$image" > /dev/null 2>&1 || die "no image $image: build it first"
done

run=behave-scrub-$$
net=$run-net
work=$run-work                 # old values, db name and the Datomic backup
pw=$(openssl rand -hex 24)     # throwaway: these containers live minutes
locked=(--read-only --cap-drop ALL --security-opt no-new-privileges:true
        --tmpfs /tmp:exec,mode=1777)

remove_containers() {
  docker rm -f "$run-pg" "$run-tx" > /dev/null 2>&1 || true
  docker network rm "$net" > /dev/null 2>&1 || true
}
cleanup() {
  remove_containers
  docker volume rm "$work" > /dev/null 2>&1 || true
  rm -f "$out.partial"
}
trap cleanup EXIT

wait_for() {   # wait_for WHAT COMMAND...: retry for up to 4 minutes
  local what=$1; shift
  for _ in {1..120}; do "$@" > /dev/null 2>&1 && return; sleep 2; done
  die "timed out waiting for $what"
}

sql() {        # one value from the Datomic database, as postgres
  docker exec -e PGPASSWORD="$pw" "$run-pg" \
    psql -h 127.0.0.1 -U postgres -d datomic -tAc "$1"
}

start_postgres() {   # fresh, empty Postgres with Datomic's table
  remove_containers
  docker network create --internal "$net" > /dev/null
  docker run -d --name "$run-pg" --network "$net" \
    -e POSTGRES_PASSWORD="$pw" -e DATOMIC_SQL_PASSWORD="$pw" \
    -v "$deploy/postgres/initdb:/docker-entrypoint-initdb.d:ro" \
    "$pg_image" > /dev/null
  # Over TCP, so it waits for the real server, not the one initdb runs.
  wait_for Postgres sql 'SELECT 1 FROM datomic_kvs LIMIT 0'
}

start_storage() {   # start_storage DUMP: fresh Postgres + transactor holding DUMP
  start_postgres
  sql 'DROP TABLE datomic_kvs' > /dev/null
  docker exec -i "$run-pg" pg_restore -U postgres -d datomic \
    --no-owner --role=datomic --exit-on-error < "$1"
  docker run -d --name "$run-tx" --network "$net" "${locked[@]}" \
    --tmpfs /var/lib/datomic:uid=10001,gid=10001,mode=0700 \
    -e DATOMIC_SQL_PASSWORD="$pw" -e DATOMIC_SQL_HOST="$run-pg" \
    -e DATOMIC_ALT_HOST="$run-tx" \
    "$datomic_image" > /dev/null
  # "Server is now live" (after a restore it first waits out the old heartbeat)
  wait_for "the transactor" docker exec "$run-tx" \
    sh -c 'grep -q AMQ221007 /var/lib/datomic/log/*.log'
}

peer() {       # peer scrub|verify|rawcheck [ARGS]: scrub_users.clj in the CMS image
  docker run --rm --network "$net" "${locked[@]}" \
    -v "$here/scrub_users.clj:/scripts/scrub_users.clj:ro" -v "$work:/work" \
    -e DATOMIC_SQL_HOST="$run-pg" -e DATOMIC_SQL_PASSWORD="$pw" \
    ${DATOMIC_DB_NAME:+-e DATOMIC_DB_NAME} \
    --entrypoint java "$cms_image" \
    -cp /app/resources:/app/app.jar clojure.main /scripts/scrub_users.clj "$@" \
    2>&1 | grep -v '^Picked up JAVA_TOOL_OPTIONS'
  return "${PIPESTATUS[0]}"
}

datomic() {    # datomic COMMAND ARGS: Datomic's own tool, in the transactor image
  docker run --rm --network "$net" "${locked[@]}" -v "$work:/work" \
    -e DATOMIC_SQL_PASSWORD="$pw" "$datomic_image" bin/datomic -Xmx1g "$@"
}

uri() {        # the Datomic URI of database $1 in this run's Postgres
  echo "datomic:sql://$1?jdbc:postgresql://$run-pg:5432/datomic?user=datomic&password=$pw"
}

docker volume create "$work" > /dev/null
docker run --rm -u 0 -v "$work:/work" --entrypoint chown "$datomic_image" 10001:10001 /work

echo "== 1/4 Restore $in into a throwaway database"
start_storage "$in"
rows_before=$(sql 'SELECT count(*) FROM datomic_kvs')

echo "== 2/4 Excise every user"
peer scrub ${admin[@]+"${admin[@]}"}
db=$(docker run --rm -v "$work:/work" --entrypoint cat "$datomic_image" /work/db-name)

echo "== 3/4 Copy only what Datomic still uses, and dump it"
datomic backup-db "$(uri "$db")" "file:/work/backup" | tail -1
start_postgres
datomic restore-db "file:/work/backup" "$(uri "$db")" | tail -1
echo "storage segments: $rows_before before, $(sql 'SELECT count(*) FROM datomic_kvs') after"
docker exec "$run-pg" pg_dump -U postgres -d datomic -Fc > "$out.partial"

echo "== 4/4 Check the copy in a second throwaway database"
start_storage "$out.partial"
peer verify
peer rawcheck
mv "$out.partial" "$out"      # only once every check has passed
echo "Done: $out has no old users."
