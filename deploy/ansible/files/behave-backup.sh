#!/usr/bin/env bash
# Daily backup of a Behave VM: the Datomic database, the files uploaded to
# the CMS, and the worksheet database all Behave visitors share. Installed by
# deploy.yml; run by behave-backup.timer, or by hand:
#   sudo systemctl start behave-backup && journalctl -u behave-backup -n 20
#
# Follows operations/tools/run-backup.clj in dev-docs (dated files, uploaded
# by FTP, the newest KEEP kept), but gets the dump from the Postgres container,
# insists on TLS, and deletes nothing unless today's backup is safely stored.
#
# Env: APP_DIR, BACKUP_NAME (starts every file name; only files with it are
# ever deleted), KEEP, and FTP_URL (ftp://HOST/FOLDER, empty for local only).
# The FTP login is in /etc/behave/backup-ftp.curlrc.
set -euo pipefail
umask 077
: "${APP_DIR:?}" "${BACKUP_NAME:?}"
[[ ${KEEP:?} =~ ^[1-9][0-9]*$ ]] || { echo "KEEP must be 1 or more" >&2; exit 1; }
export COMPOSE_FILE=compose.data.yml
curlrc=/etc/behave/backup-ftp.curlrc
dir=$APP_DIR/backups/daily
today=$(date -u +%F)
dump=$BACKUP_NAME-datomic-$today.dump
files=$BACKUP_NAME-cms-files-$today.tar.gz
worksheets=$BACKUP_NAME-worksheets-$today.sqlite
volumes=/var/lib/docker/volumes
mkdir -p "$dir"
cd "$APP_DIR/deploy"

ftp() { curl -sS --fail --ssl-reqd --connect-timeout 30 --retry 3 -K "$curlrc" "$@"; }

# Names on stdin; prints all but the newest KEEP that match "BACKUP_NAME-KIND-DATE.EXT".
expired() { # KIND EXT
  tr -d '\r' | awk -v p="$BACKUP_NAME-$1-" -v e=".$2" '
    index($0, p) == 1 { d = substr($0, length(p) + 1)
      if (length(d) == 10 + length(e) && substr(d, 11) == e &&
          d ~ /^[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]/) print }' |
    sort -r | tail -n "+$((KEEP + 1))"
}

# 1. Make today's files under a temporary name, and check they can be read back.
trap 'rm -f "$dir"/*.part' EXIT
scripts/backup-datomic.sh "$dir/$dump.part"
docker compose exec -T postgres pg_restore --list < "$dir/$dump.part" | grep -q 'TABLE DATA.*datomic_kvs' ||
  { echo "the dump has no Datomic data in it" >&2; exit 1; }
# tar exits 1 when a file changes while it is read, which is fine here.
tar -czf "$dir/$files.part" -C "$volumes/behave-cms-data/_data" . || (( $? == 1 ))
gzip -t "$dir/$files.part"
made=("$dump" "$files")
# Behave is writing this file, so copy it with SQLite's own backup, which
# waits for a write to finish and gives one consistent state.
if [[ -f $volumes/behave-app-data/_data/db.sqlite ]]; then
  sqlite3 "$volumes/behave-app-data/_data/db.sqlite" ".timeout 30000" ".backup '$dir/$worksheets.part'"
  [[ $(sqlite3 "$dir/$worksheets.part" 'PRAGMA integrity_check') == ok ]] ||
    { echo "the copy of the worksheet database is damaged" >&2; exit 1; }
  made+=("$worksheets")
else
  echo "no worksheet database yet"
fi
for f in "${made[@]}"; do mv "$dir/$f.part" "$dir/$f"; done

# 2. Upload them, and check the sizes the server reports.
if [[ -n ${FTP_URL:-} ]]; then
  for f in "${made[@]}"; do
    ftp --ftp-create-dirs -T "$dir/$f" "$FTP_URL/$f"
    there=$(ftp -I "$FTP_URL/$f" | tr -d '\r' | sed -n 's/^Content-Length: //p')
    here=$(stat -c %s "$dir/$f")
    [[ $there == "$here" ]] || { echo "$f: $here bytes here, ${there:-none} on the server" >&2; exit 1; }
    echo "uploaded $f ($here bytes)"
  done
fi

# 3. Only now, delete this VM's old ones.
for kind in "datomic dump" "cms-files tar.gz" "worksheets sqlite"; do
  read -r what ext <<< "$kind"
  for f in $(find "$dir" -maxdepth 1 -type f -printf '%f\n' | expired "$what" "$ext"); do
    rm "$dir/$f"; echo "deleted $f here"
  done
  [[ -n ${FTP_URL:-} ]] || continue
  listing=$(ftp -l "$FTP_URL/")
  folder=${FTP_URL#ftp://*/}
  for f in $(expired "$what" "$ext" <<< "$listing"); do
    ftp -o /dev/null -l -Q "DELE $folder/$f" "$FTP_URL/"; echo "deleted $f on the server"
  done
done
echo "backup done: ${made[*]}"
