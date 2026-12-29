#!/usr/bin/env bash
# Generates the Ed25519 key pairs that sign JWTs, for local development:
#   cms.pem    / cms.pub.pem    - the CMS signs user tokens with this pair
#   behave.pem / behave.pub.pem - Behave signs its sync requests with this pair
#   behave-visitor.pem / behave-visitor.pub.pem
#                               - Behave signs website visitors' anonymous
#                                 worksheet cookies with this pair
#   otp-pepper                  - the CMS keys login-code hashes with this secret
#   totp-key                    - the CMS encrypts authenticator-app secrets with this key
# Usage: scripts/gen-jwt-keys.sh [dir]   (default dir: .keys, which git ignores)
# Existing keys are never overwritten. Production keys are made the same way,
# on the server, and never committed.
set -euo pipefail

dir="${1:-.keys}"
mkdir -p "$dir"
chmod 700 "$dir"

for name in cms behave behave-visitor; do
  private="$dir/$name.pem"
  public="$dir/$name.pub.pem"
  if [[ -e "$private" ]]; then
    echo "Keeping existing $private"
  else
    (umask 077 && openssl genpkey -algorithm ed25519 -out "$private")
    echo "Wrote $private"
  fi
  openssl pkey -in "$private" -pubout -out "$public"
  echo "Wrote $public"
done

pepper="$dir/otp-pepper"
if [[ -e "$pepper" ]]; then
  echo "Keeping existing $pepper"
else
  (umask 077 && openssl rand -base64 48 > "$pepper")
  echo "Wrote $pepper"
fi

totp_key="$dir/totp-key"
if [[ -e "$totp_key" ]]; then
  echo "Keeping existing $totp_key"
else
  (umask 077 && openssl rand -base64 32 > "$totp_key")
  echo "Wrote $totp_key"
fi
