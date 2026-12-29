#!/usr/bin/env bash
# Starts a version next to the live one, then switches the VM's nginx to it.
# Usage (on the VM): sudo scripts/blue-green.sh IMAGE_TAG
#
# The images must already be on the VM. To roll back, deploy the old tag again.
#
# The new CMS migrates the shared database before it gets any visitors, so:
#   1. the database is saved first (../backups/before-TAG-TIME.dump);
#   2. if the new version fails, the old one stays live;
#   3. if the new CMS had started, the database is put back to (1). The CMS is
#      down for about a minute meanwhile; Behave doesn't use the database and
#      stays up. The state it replaces is saved too (failed-TAG-TIME.dump),
#      with any edits made during the deploy.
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
cms() { # COLOUR [DOCKER-PS-ARGS]
  docker ps -q --filter "label=com.docker.compose.project=behave-$1" \
    --filter "label=com.docker.compose.service=behave-cms" "${@:2}"
}
running() { [[ -n $(docker ps -q --filter "label=com.docker.compose.project=behave-$1") ]]; }
point_nginx_at() {
  ln -sfn "$1.conf" "$conf/active.conf"
  nginx -t -q && systemctl reload nginx
}
save_db() { # FILE: fails unless the dump is readable and has Datomic's data
  COMPOSE_FILE=compose.data.yml scripts/backup-datomic.sh "$1" &&
    docker compose -f compose.data.yml exec -T postgres pg_restore --list < "$1" |
      grep 'TABLE DATA.*datomic_kvs' > /dev/null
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
  live_cms=$(cms "$live")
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
  curl -fsS -o /dev/null --retry 60 --retry-delay 2 --retry-all-errors \
    "http://127.0.0.1:$(port "$live" behave_cms)/login" 2> /dev/null ||
    { db+="; THE OLD CMS IS NOT ANSWERING"; ok=0; }
  (( ok ))
}

step=starting before=
cleanup() {
  set +e
  case $step in
    starting | switching)
      say "FAILED while $step"
      [[ $step == starting ]] || point_nginx_at "$live"
      # Started, even if it has died since: it may have written to the database.
      local wrote=; [[ -n $before && -n $(cms "$new" -a --filter status=running --filter status=exited \
        --filter status=restarting --filter status=dead) ]] && wrote=1
      app "$new" stop
      local icon=":x:"
      if [[ -n $wrote ]]; then restore_db || icon=":rotating_light: ACTION NEEDED."; fi
      # The failed container must not count as started next time.
      app "$new" logs --tail 200 --no-color > "$backups/failed-$IMAGE_TAG-$now.log" 2>&1
      app "$new" rm -f > /dev/null 2>&1
      [[ $new == "$live" ]] || tell "$icon Deploy of \`$IMAGE_TAG\` failed while $step. The previous version is live; $db. Log: failed-$IMAGE_TAG-$now.log" ;;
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
curl -fsS -o /dev/null "http://127.0.0.1:$(port "$new" behave_app)/"
curl -fsS -o /dev/null "http://127.0.0.1:$(port "$new" behave_cms)/login"

if [[ $new != "$live" ]]; then
  step=switching
  # Workers that may still be sending requests to $live after the reload.
  old_workers=$(pgrep -f '^nginx: worker process' || true)
  point_nginx_at "$new"
  # nginx answers only its own site names, so ask for the Behave one.
  host=$(sed -nE '/^# Behave$/,/^}/s/^ *server_name ([^ ;]+).*/\1/p' /etc/nginx/conf.d/behave.conf)
  curl -fsSk -o /dev/null --resolve "$host:443:127.0.0.1" "https://$host/"
  step=draining
  say "$new is live; letting $live finish its requests"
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
tell ":white_check_mark: \`$IMAGE_TAG\` is live ($new)"
