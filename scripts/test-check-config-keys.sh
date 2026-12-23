#!/usr/bin/env bash
# Tests for scripts/check-config-keys.sh: the real repository passes, and each way the generated page can go stale
# fails with a message naming it. No sbt is needed. Every case copies the page and every reference.conf the check
# reads into a scratch directory, changes one thing, and runs the check there. The files changed are picked from the
# real ones, so a new or moved module does not touch this test.
#
# Usage: scripts/test-check-config-keys.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECK="${CONFIG_KEYS_CHECK:-$REPO_ROOT/scripts/check-config-keys.sh}"   # CONFIG_KEYS_CHECK: test another copy
PAGE="docs/reference/configuration-keys.md"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PASSED=0
FAILED=0

FILES="$(cd "$REPO_ROOT" && find modules -path '*/src/main/resources/reference.conf' -not -path '*/target/*' | LC_ALL=C sort)"
FIRST="$(printf '%s\n' "$FILES" | head -1)"
LAST="$(printf '%s\n' "$FILES" | tail -1)"

fresh() {
  rm -rf "$WORK/repo"
  mkdir -p "$WORK/repo/docs/reference"
  cp "$REPO_ROOT/$PAGE" "$WORK/repo/$PAGE"
  while IFS= read -r f; do
    mkdir -p "$WORK/repo/$(dirname "$f")"
    cp "$REPO_ROOT/$f" "$WORK/repo/$f"
  done <<< "$FILES"
}

# expect NAME pass|fail [TEXT]: run the check on the scratch copy; a failure's output must include TEXT
expect() {
  local name="$1" want="$2" text="${3:-}" out status
  set +e
  out="$("$CHECK" --root "$WORK/repo" 2>&1)"
  status=$?
  set -e
  if [ "$want" = pass ] && [ "$status" -eq 0 ]; then
    PASSED=$((PASSED + 1))
  elif [ "$want" = fail ] && [ "$status" -ne 0 ] && { [ -z "$text" ] || printf '%s' "$out" | grep -qF -- "$text"; }; then
    PASSED=$((PASSED + 1))
  else
    FAILED=$((FAILED + 1))
    echo "FAIL: $name (wanted $want${text:+ naming '$text'}, exit $status)"
    printf '%s\n' "$out" | sed 's/^/    /'
  fi
}

fresh
expect "the committed page is up to date" pass

fresh
printf '\n# a new comment\n' >> "$WORK/repo/$FIRST"
expect "a changed reference.conf" fail "$FIRST changed since the page was generated"

fresh
rm "$WORK/repo/$LAST"
expect "a removed reference.conf" fail "$LAST is gone since the page was generated"

fresh
mkdir -p "$WORK/repo/modules/brand-new/src/main/resources"
printf 'llm4s { brandNew { enabled = true } }\n' > "$WORK/repo/modules/brand-new/src/main/resources/reference.conf"
expect "a new reference.conf" fail "modules/brand-new/src/main/resources/reference.conf is new"

fresh
mkdir -p "$WORK/repo/modules/brand-new/target/src/main/resources"
printf 'llm4s { x = 1 }\n' > "$WORK/repo/modules/brand-new/target/src/main/resources/reference.conf"
expect "a reference.conf under target/ is not a source" pass

fresh
printf '| `llm4s.handwritten` | string | - | - | - | Added by hand. |\n' >> "$WORK/repo/$PAGE"
expect "a page edited by hand" fail "was edited after it was generated"

fresh
python3 - "$WORK/repo/$PAGE" <<'PY'
import sys
p = sys.argv[1]
lines = open(p, encoding="utf-8").read().split("\n")
open(p, "w", encoding="utf-8").write("\n".join(l for l in lines if not l.startswith("source ")))
PY
expect "a record listing no sources" fail "is new since the page was generated"

fresh
python3 - "$WORK/repo/$PAGE" <<'PY'
import sys
p = sys.argv[1]
text = open(p, encoding="utf-8").read()
start = text.index("<!-- config-keys-record")
end = text.index("-->\n", start) + 4
open(p, "w", encoding="utf-8").write(text[:start] + text[end:])
PY
expect "a page without its record" fail "no '<!-- config-keys-record'"

fresh
rm "$WORK/repo/$PAGE"
expect "no page at all" fail "does not exist"

echo "$PASSED passed, $FAILED failed"
[ "$FAILED" -eq 0 ]
