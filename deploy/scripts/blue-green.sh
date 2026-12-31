#!/usr/bin/env bash
# Starts a version next to the live one, then switches the VM's nginx to it.
# Usage (on the VM): sudo scripts/blue-green.sh IMAGE_TAG
#
# The images must already be on the VM. To roll back, deploy the old tag again.
#
# The CMS switches without a gap. Behave has one of a few seconds: every
# visitor shares one worksheet database (db.sqlite on the behave-app-data
# volume), and each Behave keeps it in memory, so two that both write would
# lose each other's changes. So:
#   1. the new version starts and is checked while the old one serves.
#      Starting only reads the worksheet database, and nothing sends the new
#      Behave a request that writes;
#   2. the old Behave is stopped, and the worksheet database is copied to
#      ../backups/before-TAG-TIME.sqlite;
#   3. the new Behave reads the database again (GET /api/init), and nginx
#      switches to the new version. Until then nginx answers 503.
# If anything fails, the old Behave is started again and stays live.
#
# The new CMS migrates its own database before it gets any visitors, so:
#   1. that database is saved first (../backups/before-TAG-TIME.dump);
#   2. if the new version fails, the old one stays live;
#   3. if the new CMS had started, the database is put back to (1). The CMS is
#      down for about a minute meanwhile. The state it replaces is saved too
#      (failed-TAG-TIME.dump), with any edits made during the deploy.
#
# The outcome is posted to Mattermost if .env has MATTERMOST_WEBHOOK_URL.
set -euo pipefail
umask 077   # dumps and logs are for root only
export IMAGE_TAG=${1:?usage: sudo $0 IMAGE_TAG}
[[ $(id -u) == 0 ]] || { echo "run with sudo" >&2; exit 1; }
cd "$(dirname "$0")/.."
exec 9> /run/behave-deploy.lock
flock -n 9 || { echo "another deploy is running" >&2; exit 1; }

conf=/etc/nginx/behave
backups=$PWD/../backups
now=$(date -u +%Y%m%dT%H%M%S)
say() { echo "==> $*"; }
setting() { sed -nE "s/^$1='?([^']*)'?$/\1/p" .env; }
tell() { # says it and posts it; never fails
  say "$*"
  MATTERMOST_WEBHOOK_URL=$(setting MATTERMOST_WEBHOOK_URL) \
    ci/notify.sh "$(setting DEPLOY_ENV | grep . || hostname -s)" "$*" || true
}
port() { sed -nE "s/^upstream $2 .*:([0-9]+);.*/\1/p" "$conf/$1.conf"; }
app() { # COLOUR COMPOSE-ARGS...
  COLOUR=$1 BEHAVE_PORT=$(port "$1" behave_app) CMS_PORT=$(port "$1" behave_cms) \
    docker compose -f compose.app.yml "${@:2}"
}
container() { # COLOUR SERVICE [DOCKER-PS-ARGS]
  docker ps -q --filter "label=com.docker.compose.project=behave-$1" \
    --filter "label=com.docker.compose.service=$2" "${@:3}"
}
running() { [[ -n $(docker ps -q --filter "label=com.docker.compose.project=behave-$1") ]]; }
answers() { # URL: waits up to 2 minutes for it
  curl -fsS -o /dev/null --retry 60 --retry-delay 2 --retry-all-errors "$1" 2> /dev/null
}
point_nginx_at() {
  ln -sfn "$1.conf" "$conf/active.conf"
  nginx -t -q && systemctl reload nginx
}
save_db() { # FILE: fails unless the dump is readable and has Datomic's data
  COMPOSE_FILE=compose.data.yml scripts/backup-datomic.sh "$1" &&
    docker compose -f compose.data.yml exec -T postgres pg_restore --list < "$1" |
      grep 'TABLE DATA.*datomic_kvs' > /dev/null
}
behave_data() { docker volume inspect -f '{{.Mountpoint}}' behave-app-data; }
# Copies the worksheet database, with its journal if a write was cut short.
# Only while no Behave is writing it.
save_worksheets() { # FILE
  local data f
  data=$(behave_data)
  for f in "$data"/db.sqlite*; do
    [[ ! -e $f ]] || cp --preserve=timestamps "$f" "$1${f#"$data"/db.sqlite}"
  done
}

live=$(basename "$(readlink "$conf/active.conf")" .conf)
new=$live
if running "$live"; then
  [[ $live == blue ]] && new=green || new=blue
fi

# Puts the database back to $before. Prints nothing but progress; sets $db to
# what happened, for the message.
db='database not changed'
restore_db() {
  local failed=$backups/failed-$IMAGE_TAG-$now.dump live_cms ok=1
  live_cms=$(container "$live" behave-cms)
  say "putting the database back; the CMS is down meanwhile"
  # Stop it before saving, so that its last edits are in the file.
  docker stop "$live_cms" > /dev/null
  if ! save_db "$failed"; then
    db="DATABASE NOT RESTORED: could not save its current state first"; ok=0
  elif ! COMPOSE_FILE=compose.data.yml scripts/restore-datomic.sh "$before"; then
    db="DATABASE NOT RESTORED: the restore from $(basename "$before") failed"; ok=0
  else
    db="database restored from $(basename "$before"); edits made during the deploy are only in $(basename "$failed")"
  fi
  # Whatever happened, the old version needs its database and its CMS.
  docker compose -f compose.data.yml up -d --wait --no-recreate || ok=0
  docker start "$live_cms" > /dev/null
  answers "http://127.0.0.1:$(port "$live" behave_cms)/login" ||
    { db+="; THE OLD CMS IS NOT ANSWERING"; ok=0; }
  (( ok ))
}

step=starting before='' old_behave=''
cleanup() {
  set +e
  case $step in
    starting | 'handing over')
      say "FAILED while $step"
      local icon=":x:" wrote='' behave=''
      # Started, even if it has died since: it may have written to the database.
      [[ -n $before && -n $(container "$new" behave-cms -a --filter status=running --filter status=exited \
        --filter status=restarting --filter status=dead) ]] && wrote=1
      if [[ $step != starting ]]; then
        point_nginx_at "$live"
        # Behave first: it is down. The new one must stop before the old one
        # opens the worksheet database again.
        app "$new" stop behave
        if [[ -n $old_behave ]]; then
          docker start "$old_behave" > /dev/null
          answers "http://127.0.0.1:$(port "$live" behave_app)/" ||
            { behave=" THE OLD BEHAVE IS NOT ANSWERING."; icon=":rotating_light: ACTION NEEDED."; }
        fi
      fi
      app "$new" stop
      if [[ -n $wrote ]]; then restore_db || icon=":rotating_light: ACTION NEEDED."; fi
      # The failed container must not count as started next time.
      app "$new" logs --tail 200 --no-color > "$backups/failed-$IMAGE_TAG-$now.log" 2>&1
      app "$new" rm -f > /dev/null 2>&1
      [[ $new == "$live" ]] || tell "$icon Deploy of \`$IMAGE_TAG\` failed while $step. The previous version is live;$behave $db. Log: failed-$IMAGE_TAG-$now.log" ;;
    draining)
      tell ":warning: \`$IMAGE_TAG\` is live, but the previous version was not stopped" ;;
  esac
}
trap cleanup EXIT

docker volume create behave-app-data > /dev/null
docker volume create behave-cms-data > /dev/null
docker compose -f compose.data.yml up -d --wait --no-recreate
mkdir -p "$backups"
if [[ $new != "$live" ]]; then
  app "$new" rm -sf > /dev/null 2>&1   # left over from the last switch
  before=$backups/before-$IMAGE_TAG-$now.dump
  say "saving the database"
  save_db "$before" || { before=; say "could not save the database"; exit 1; }
fi

say "starting $IMAGE_TAG as $new"
app "$new" up -d --wait --wait-timeout 300
new_behave=http://127.0.0.1:$(port "$new" behave_app)
curl -fsS -o /dev/null "$new_behave/"
curl -fsS -o /dev/null "http://127.0.0.1:$(port "$new" behave_cms)/login"

if [[ $new != "$live" ]]; then
  # Workers that may still be sending requests to $live after the reload.
  old_workers=$(pgrep -f '^nginx: worker process' || true)
  # nginx answers only its own site names, so ask for the Behave one.
  host=$(sed -nE '/^# Behave$/,/^}/s/^ *server_name ([^ ;]+).*/\1/p' /etc/nginx/conf.d/behave.conf)
  step='handing over'
  old_behave=$(container "$live" behave)
  say "stopping the old Behave; the site is down until $new takes over"
  down_at=$(date +%s%N)
  [[ -z $old_behave ]] || docker stop "$old_behave" > /dev/null
  save_worksheets "$backups/before-$IMAGE_TAG-$now.sqlite"
  curl -fsS -o /dev/null "$new_behave/api/init"
  point_nginx_at "$new"
  # The reload is not instant: for a moment the old workers still answer, and
  # their Behave is stopped. Allow 10 seconds.
  for try in {1..50}; do
    curl -fsSk -o /dev/null --resolve "$host:443:127.0.0.1" "https://$host/" 2> /dev/null && break
    (( try < 50 )) || { say "the site does not answer through nginx"; exit 1; }
    sleep 0.2
  done
  gap=$(( ($(date +%s%N) - down_at) / 100000000 ))   # tenths of a second
  step=draining
  say "$new is live (Behave was down for $((gap / 10)).$((gap % 10)) s); letting $live finish its requests"
  # The reload returns before the old workers start shutting down, so wait for
  # those exact processes to exit (up to 60 s), not for a "shutting down" one.
  for _ in {1..60}; do
    alive=0
    for pid in $old_workers; do kill -0 "$pid" 2> /dev/null && alive=1; done
    (( alive )) || break
    sleep 1
  done
  app "$live" stop
fi
step=done
# A layout published from the CMS is on the volume and outlives the deploy:
# Behave serves it, not the one in the new image. Say so when this version
# changed the VMS, because that layout is from before the change.
note=''
layout=$(behave_data)/resources/public/layout.msgpack
migrations=$(app "$new" logs --no-color behave-cms 2> /dev/null | grep -c ' Applied: ' || true)
if (( migrations )) && [[ -f $layout ]]; then
  note=". Its $migrations CMS migration(s) changed the VMS: press Publish in the CMS, or Behave keeps the layout published on $(date -u -r "$layout" +%F)"
fi
tell ":white_check_mark: \`$IMAGE_TAG\` is live ($new)$note"
