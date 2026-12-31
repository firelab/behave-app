#!/usr/bin/env bash
# Creates a self-signed TLS certificate in deploy/nginx/certs/ for local and
# test use. Production supplies its own tls.crt/tls.key there (README.org).
#
# Usage: deploy/scripts/dev-cert.sh [--force] [NAME ...]
# Without NAMEs the certificate covers every hostname the stack knows about.
set -euo pipefail
force=false
if [[ "${1:-}" == "--force" ]]; then force=true; shift; fi
names=("$@")
if [[ ${#names[@]} -eq 0 ]]; then
  names=(behave.sig-gis.com behave-classroom.sig-gis.com
         firelab.sig-gis.com firelab-dev.sig-gis.com
         behave.localhost vms.localhost datomic.localhost localhost)
fi

cd "$(dirname "$0")/../nginx"
mkdir -p certs
if [[ -f certs/tls.crt && $force == false ]]; then
  echo "certs/tls.crt exists; use --force to replace it"; exit 0
fi
san=$(printf 'DNS:%s,' "${names[@]}")
openssl req -x509 -newkey rsa:2048 -nodes -days 30 \
  -subj "/CN=${names[0]}" -addext "subjectAltName=${san%,}" \
  -keyout certs/tls.key -out certs/tls.crt
chmod 644 certs/tls.key   # read by the nginx worker inside the container
echo "wrote $(pwd)/certs/tls.{crt,key} for: ${names[*]}"
