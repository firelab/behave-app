#!/usr/bin/env bash
# Adds the first CMS super-admin and prints their set-password link.
# Usage (on the VM): sudo scripts/create-admin.sh EMAIL "FULL NAME"
#
# Runs in the live CMS container, against the live database. It works once:
# it refuses if any super-admin exists. The link works for an hour; after
# that, use Forgot password on the login page.
set -euo pipefail
(( $# == 2 )) || { echo "usage: sudo $0 EMAIL \"FULL NAME\"" >&2; exit 2; }
[[ $(id -u) == 0 ]] || { echo "run with sudo" >&2; exit 1; }

live=$(basename "$(readlink /etc/nginx/behave/active.conf)" .conf)
cms=$(docker ps -q --filter "label=com.docker.compose.project=behave-$live" \
                   --filter "label=com.docker.compose.service=behave-cms")
[[ -n $cms ]] || { echo "no CMS is running for $live; deploy first" >&2; exit 1; }

# A second JVM next to the CMS's own, so keep its heap small.
exec docker exec -e APP_MAIN=behave-cms.create-admin -e JAVA_TOOL_OPTIONS=-Xmx384m \
  "$cms" /usr/local/bin/entrypoint.sh "$1" "$2"
