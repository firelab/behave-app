#!/usr/bin/env bash
# Deploys the commit this VM's branch points at, if CI signed its images.
# Installed by deploy.yml (auto_deploy_branch); run every 2 minutes by
# behave-deploy.timer. By hand:
#   sudo systemctl start behave-deploy; journalctl -u behave-deploy -n 40
#
# Nothing from the repository is unpacked or run until all three images carry
# a signature made by server-images.yml, on main, for exactly that commit.
# Then scripts/blue-green.sh does the deploy, and undoes it if it fails.
# Each commit is tried once: after a failure, or after going back to an old
# version by hand, nothing happens until the branch moves.
#
# Env: APP_DIR, BRANCH, STATE_DIRECTORY (systemd sets it), TRUSTED_ROOT.
set -euo pipefail
: "${APP_DIR:?}" "${BRANCH:?}" "${STATE_DIRECTORY:?}" "${TRUSTED_ROOT:?}"
repo=firelab/behave-app
git_url=https://github.com/$repo.git
prefix=${IMAGE_PREFIX:-ghcr.io/$repo}
state=$STATE_DIRECTORY
err=$state/last-error
cd "$APP_DIR/deploy"

setting() { sed -nE "s/^$1='?([^']*)'?$/\1/p" .env; }
tell() { # says it and posts it; never fails
  echo "==> $*"
  MATTERMOST_WEBHOOK_URL=$(setting MATTERMOST_WEBHOOK_URL) \
    ci/notify.sh "$(setting DEPLOY_ENV | grep . || hostname -s)" "$*" || true
}
# Stops here; the timer tries again. Posts once, when it has lasted an hour
# (CI takes a while), or straight away with "now".
not_yet() { # WHAT REASON [now]
  local what='' since=0 told=''
  [[ ! -f $state/waiting ]] || read -r what since told < "$state/waiting"
  [[ $what == "$1" ]] || { since=$(date +%s) told=; }
  echo "$1: $2"
  if [[ -z $told ]] && { [[ ${3:-} == now ]] || (( $(date +%s) - since >= 3600 )); }; then
    tell ":no_entry: Not deploying \`$1\` ($BRANCH): $2"
    told=told
  fi
  echo "$1 $since $told" > "$state/waiting"
  exit 0
}

# 1. Is there anything new?
sha=$(git ls-remote --exit-code "$git_url" "refs/heads/$BRANCH" 2> "$err" | cut -f1) || true
[[ $sha =~ ^[0-9a-f]{40}$ ]] || not_yet "$BRANCH" "can't read the branch from GitHub"
tag=${sha:0:8}
if [[ $sha == "$(cat "$state/tried" 2> /dev/null)" ]]; then rm -f "$state/waiting"; exit 0; fi
if docker ps --format '{{.Image}}' | grep -x "behave-docker-behave:$tag" > /dev/null; then
  echo "$sha" > "$state/tried"; exit 0   # deployed by hand
fi
# Someone is deploying by hand: leave this commit for the next run.
flock -n /run/behave-deploy.lock true || { echo "another deploy is running"; exit 0; }

# 2. Are its images signed? Offline: against the keys Ansible installed.
declare -A image
for name in behave behave-cms datomic; do
  rc=0
  digest=$(cosign verify --trusted-root "$TRUSTED_ROOT" --offline --output json \
    --certificate-oidc-issuer https://token.actions.githubusercontent.com \
    --certificate-identity "https://github.com/$repo/.github/workflows/server-images.yml@refs/heads/main" \
    --certificate-github-workflow-repository "$repo" \
    --certificate-github-workflow-ref refs/heads/main \
    --certificate-github-workflow-sha "$sha" \
    "$prefix/$name:sha-$sha" 2> "$err" |
    jq -r '.[0].critical.image["docker-manifest-digest"]') || rc=$?
  case $rc in # cosign's exit codes
    0) ;;
    10 | 11) not_yet "$tag" "no signed $name image (yet)" ;;
    12 | 13) not_yet "$tag" "THE SIGNATURE ON ITS $name IMAGE IS NOT OURS" now ;;
    *) not_yet "$tag" "can't check the $name image: $(grep -m1 -i error "$err" | cut -c1-200)" ;;
  esac
  [[ $digest =~ ^sha256:[0-9a-f]{64}$ ]] || not_yet "$tag" "can't check the $name image: no digest"
  image[$name]=$prefix/$name@$digest
done

# 3. Fetch everything before changing anything.
[[ -d $state/repo.git ]] || git init -q --bare "$state/repo.git"
git -C "$state/repo.git" fetch -q --depth 1 "$git_url" "$sha" 2> "$err" ||
  not_yet "$tag" "can't fetch the commit from GitHub"
for name in "${!image[@]}"; do
  docker pull -q "${image[$name]}" > /dev/null 2> "$err" || not_yet "$tag" "can't pull the $name image"
done

# 4. Deploy. From here on, this commit counts as tried.
# A stop or reboot now ends Docker Compose, not this script or blue-green.sh:
# they still put the old version back. (The service allows 10 minutes.)
trap '' TERM
echo "deploying $sha"
echo "$sha" > "$state/tried"
rm -f "$state/waiting"
for name in behave behave-cms; do docker tag "${image[$name]}" "behave-docker-$name:$tag"; done
tar -C "$APP_DIR" --exclude=deploy/keys --exclude=deploy/.env -cf "$state/previous.tar" deploy scripts
rc=0
{
  git -C "$state/repo.git" archive "$sha" deploy scripts/gen-jwt-keys.sh | tar -C "$APP_DIR" -x --no-same-owner &&
    datomic=$(docker compose -f compose.data.yml config --images | grep '^behave-docker-datomic:') &&
    { docker image inspect "$datomic" > /dev/null 2>&1 || docker tag "${image[datomic]}" "$datomic"; }
} || { rc=1; tell ":x: Deploy of \`$tag\` failed before it started; nothing changed"; }
(( rc )) || scripts/blue-green.sh "$tag" || rc=$?   # it reports the outcome itself
# The tags are enough; without these, old images can be deleted.
for name in "${!image[@]}"; do docker rmi "${image[$name]}" > /dev/null 2>&1 || true; done
if (( rc )); then
  tar -C "$APP_DIR" -xf "$state/previous.tar"   # the files that go with the live version
  exit 1
fi

# 5. blue-green.sh never touches the databases: say so if they are out of date.
if [[ -n $(COMPOSE_FILE=compose.data.yml docker compose ps -q datomic-transactor) ]] &&
  ! docker ps --format '{{.Image}}' | grep -x "$datomic" > /dev/null; then
  tell ":warning: \`$tag\` needs a newer Datomic: restart the databases by hand (deploy/ansible/README.org)"
fi
# Keep the 3 newest versions; Docker refuses to delete one a container uses.
for name in behave behave-cms; do
  docker images --format '{{.Repository}}:{{.Tag}}' "behave-docker-$name" | tail -n +4 |
    while read -r old; do docker rmi "$old" > /dev/null 2>&1 || true; done
done
