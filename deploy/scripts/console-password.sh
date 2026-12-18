#!/usr/bin/env bash
# Sets the HTTP basic-auth login for the Datomic console behind nginx.
# Usage: deploy/scripts/console-password.sh USER   (prompts for the password)
set -euo pipefail
user=${1:?usage: $0 USER}
cd "$(dirname "$0")/../nginx"
mkdir -p auth
read -rsp "Password for ${user}: " pw; echo
printf '%s:%s\n' "$user" "$(openssl passwd -apr1 "$pw")" > auth/console.htpasswd
chmod 644 auth/console.htpasswd
echo "wrote $(pwd)/auth/console.htpasswd"
