#!/usr/bin/env bash
# Checks that a Behave server in per-visitor mode keeps two visitors apart.
# Usage: scripts/check-per-visitor.sh [base-url] [data-dir]
#   base-url  default http://localhost:8081
#   data-dir  the server's :worksheets :data-dir; when given, also checks that
#             no upload or download temp file is left behind (local servers)
# Creates a few throwaway visitor databases, which the hourly sweep removes.
# Exits non-zero if any check fails.
set -uo pipefail

URL="${1:-http://localhost:8081}"
DATA="${2:-}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
TX=536870913
fails=0

tok() { cat "$W/$1.tok" 2>/dev/null; }

# req WHO METHOD PATH [curl args...]: prints the status; the body lands in
# $W/last.body, and a visitor cookie the response sets is kept for WHO.
req() {
  local who=$1 method=$2 path=$3; shift 3
  local cookie=(); [[ -s "$W/$who.tok" ]] && cookie=(-H "Cookie: behave_visitor=$(tok "$who")")
  local status set
  status=$(curl -s -o "$W/last.body" -D "$W/last.hdr" -w '%{http_code}' -X "$method" "${cookie[@]}" \
                -H 'Accept: application/edn' "$@" "$URL$path")
  set=$(grep -i '^set-cookie: behave_visitor=' "$W/last.hdr" | sed -E 's/^[^=]*=([^;]*);.*/\1/' | tr -d '\r')
  [[ -n "$set" ]] && printf '%s' "$set" > "$W/$who.tok"
  echo "$status"
}
post_edn() { req "$1" POST "$2" -H 'Content-Type: application/edn' -H 'X-Requested-With: XMLHttpRequest' --data-binary "$3"; }
pass()  { echo "PASS  $1"; }
fail()  { echo "FAIL  $1"; fails=$((fails + 1)); }
check() { if [[ "$2" == "$3" ]]; then pass "$1"; else fail "$1 (got: $2, want: $3)"; fi; }
has()   { if grep -aq -- "$2" "$W/last.body"; then pass "$1"; else fail "$1"; fi; }
hasnt() { if grep -aq -- "$2" "$W/last.body"; then fail "$1"; else pass "$1"; fi; }
no_temp_files() {
  [[ -z "$DATA" ]] && return
  check "$1" "$(find "$DATA/tmp" -type f 2>/dev/null | wc -l | tr -d ' ')" 0
}

echo "== A creates a worksheet with a note"
check "A's first write" "$(post_edn A /api/sync "{:tx-data [[1 :worksheet/uuid \"ws-a\" $TX true] [1 :worksheet/name \"A-worksheet\" $TX true] [2 :note/content \"A-secret-note\" $TX true] [1 :worksheet/notes 2 $TX true]]}")" 201
check "A got a visitor cookie" "$([[ -s $W/A.tok ]] && echo yes)" yes
req A GET /api/init >/dev/null; has "A sees A's note" "A-secret-note"

echo "== B sees none of it, and can't change it"
check "B init" "$(req B GET /api/init)" 200; check "B's init is empty" "$(cat "$W/last.body")" "[]"
check "B sync" "$(req B GET /api/sync)" 200; check "B's sync is empty" "$(cat "$W/last.body")" "[]"
check "B's reads set no cookie" "$([[ -s $W/B.tok ]] && echo yes || echo no)" no
check "B writes the same ids" "$(post_edn B /api/sync "{:tx-data [[1 :worksheet/uuid \"ws-a\" $TX true] [1 :worksheet/name \"B-overwrote\" $TX true] [2 :note/content \"B-note\" $TX true]]}")" 201
req B GET /api/init >/dev/null; has "B sees B's worksheet" "B-overwrote"; hasnt "B never sees A's note" "A-secret-note"
req A GET /api/init >/dev/null; has "A's worksheet is unchanged" "A-worksheet"; hasnt "A never sees B's note" "B-note"

echo "== CSRF and close"
check "a POST without X-Requested-With" "$(req C POST /api/sync -H 'Content-Type: text/plain' --data-binary '{:tx-data [[1 :worksheet/name "x" 1 true]]}')" 403
check "/api/close" "$(req A GET /api/close)" 404

echo "== Save"
check "A saves ws-a" "$(post_edn A /api/save '{:ws-uuid "ws-a" :file-name "a.bp7"}')" 200
cp "$W/last.body" "$W/a.bp7"
has "A's download holds A's note" "A-secret-note"; hasnt "and none of B's" "B-note"
check "a new visitor can't save ws-a" "$(post_edn D /api/save '{:ws-uuid "ws-a" :file-name "x.bp7"}')" 400
sleep 1; no_temp_files "no download temp file is left"

echo "== Open"
post_edn A /api/sync "{:tx-data [[3 :note/content \"A-later-note\" $((TX + 5)) true]]}" >/dev/null
check "A opens the saved file" "$(req A POST /api/open -H 'X-Requested-With: XMLHttpRequest' -F "file=@$W/a.bp7")" 200
req A GET /api/init >/dev/null; has "A has the file's note" "A-secret-note"; hasnt "A's later note is gone" "A-later-note"
req B GET /api/init >/dev/null; has "B is untouched" "B-overwrote"; hasnt "B has none of A's" "A-secret-note"
no_temp_files "no upload temp file is left"

echo
if (( fails )); then echo "$fails check(s) failed"; exit 1; else echo "All checks passed"; fi
