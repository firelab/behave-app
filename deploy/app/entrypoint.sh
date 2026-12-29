#!/usr/bin/env bash
# Starts a Behave JVM (behave or behave-cms) from /app/app.jar.
#
# Both apps read `config.edn` from the classpath, and both write files into
# the classpath directory that holds `public/` (VMS sync output, CMS uploads).
# So the classpath is, in order:
#   /etc/app                   config.edn (mounted, or rendered below)
#   /var/lib/app/resources     writable `public/` on the data volume
#   /app/resources             files the app must read from a directory (CMS migrations)
#   /app/app.jar               the uberjar built from source
set -euo pipefail

conf_dir=/etc/app
render_dir=/tmp/app-config

# Escapes a value for use inside an EDN string literal.
edn_escape() {
  local v=$1
  v=${v//\\/\\\\}
  v=${v//\"/\\\"}
  printf '%s' "$v"
}

# Replaces every ${VAR} in the template with the escaped value of VAR.
# VAR_FILE (a Docker secret path) takes precedence over VAR.
render_config() {
  local out
  out=$(cat /app/config.edn.tmpl)
  local name
  for name in $(grep -o '\${[A-Z0-9_]*}' /app/config.edn.tmpl | sort -u | tr -d '${}'); do
    local file_var="${name}_FILE" value
    if [[ -n "${!file_var:-}" ]]; then
      value=$(cat "${!file_var}")
    elif [[ -n "${!name+x}" ]]; then
      value=${!name}
    else
      echo "entrypoint: required variable ${name} is not set" >&2
      exit 1
    fi
    out=${out//"\${${name}}"/$(edn_escape "$value")}
  done
  mkdir -p "$render_dir"
  printf '%s\n' "$out" > "$render_dir/config.edn"
}

if [[ -f "$conf_dir/config.edn" ]]; then
  cp_conf=$conf_dir                  # an operator-supplied config.edn wins
else
  render_config
  cp_conf=$render_dir
fi

mkdir -p /var/lib/app/resources/public

exec java ${JAVA_OPTS:-} \
  -cp "$cp_conf:/var/lib/app/resources:/app/resources:/app/app.jar" \
  clojure.main -m "$APP_MAIN" "$@"
