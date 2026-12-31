#!/usr/bin/env bash
# Posts one message to Mattermost (#behave) through an incoming webhook, with
# the environment first, in bold. Never fails and never waits long: a
# notification problem must not fail or hold up a deploy. 3 tries, 5 s each,
# then one log line that doesn't contain the webhook URL (it is a secret).
#
#   MATTERMOST_WEBHOOK_URL=... deploy/ci/notify.sh ENVIRONMENT TEXT
set -uo pipefail
env=${1:?usage: $0 ENVIRONMENT TEXT} text=${2:?usage: $0 ENVIRONMENT TEXT}
url=${MATTERMOST_WEBHOOK_URL:-}
[[ -n $url ]] || { echo "mattermost: no webhook URL set; not posting"; exit 0; }
body=$(jq -nc --arg t "**${env^^}** $text" '{text: $t}')
code=000
for try in 1 2 3; do
  # The URL goes to curl through a config on a file descriptor, not argv.
  code=$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 3 --max-time 5 \
    -H 'Content-Type: application/json' --data-binary "$body" \
    -K <(printf 'url = "%s"\n' "$url")) || true
  [[ $code == 200 ]] && exit 0
  ((try == 3)) || sleep 1
done
echo "mattermost: post failed (HTTP $code) after 3 tries; carrying on"
exit 0
