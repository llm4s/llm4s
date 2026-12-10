#!/usr/bin/env bash
# Fails when docs/reference/configuration-keys.md is stale (#3774), with no sbt.
#
# `sbt generateConfigKeys` (project/ConfigKeys.scala) writes the page from every module's
# src/main/resources/reference.conf and records, in a comment after its front matter, the SHA-256 of each file it read
# and of its own text. This recomputes them: a reference.conf that changed, appeared or went away since the page was
# generated fails, and so does a page edited by hand. Quick Checks also runs `sbt generateConfigKeys` and diffs the
# page, which catches what no hash can (a change to the generator itself).
#
# Usage: scripts/check-config-keys.sh [--root DIR]
#   --root DIR  check the repository at DIR (default: this one); scripts/test-check-config-keys.sh uses it
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="$(cd "${2:?--root needs a directory}" && pwd)"; shift 2 ;;
    -h|--help) sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed '$d'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

PAGE_REL="docs/reference/configuration-keys.md"
PAGE="$ROOT/$PAGE_REL"
FIX="Run 'sbt generateConfigKeys' and commit $PAGE_REL."
START='<!-- config-keys-record'

sha256() {
  if command -v sha256sum > /dev/null; then sha256sum | cut -d' ' -f1; else shasum -a 256 | cut -d' ' -f1; fi
}

[ -f "$PAGE" ] || { echo "::error::$PAGE_REL does not exist. $FIX"; exit 1; }

# the record: the lines from its start marker to the first `-->` after it
record="$(awk -v s="$START" '$0 == s { on = 1 } on { print } on && $0 == "-->" { exit }' "$PAGE")"
if [ -z "$record" ] || ! printf '%s\n' "$record" | tail -1 | grep -qx -- '-->'; then
  echo "::error::$PAGE_REL has no '$START' ... '-->' record of what it was generated from. $FIX"
  exit 1
fi

problems=()

# the page's own text, the record taken out
recorded_page="$(printf '%s\n' "$record" | awk '$1 == "page" { print $2 }')"
actual_page="$(awk -v s="$START" '$0 == s { on = 1 } !on { print } on && $0 == "-->" { on = 0 }' "$PAGE" | sha256)"
if [ "$recorded_page" != "$actual_page" ]; then
  problems+=("$PAGE_REL was edited after it was generated: it is generated, never edited by hand")
fi

# every reference.conf, as the generator finds them
actual_files="$(cd "$ROOT" && find modules -path '*/src/main/resources/reference.conf' -not -path '*/target/*' | LC_ALL=C sort)"
recorded_files="$(printf '%s\n' "$record" | awk '$1 == "source" { print $2 }')"
while IFS= read -r f; do
  [ -n "$f" ] || continue
  if ! printf '%s\n' "$recorded_files" | grep -qxF -- "$f"; then
    problems+=("$f is new since the page was generated")
  fi
done <<< "$actual_files"
while IFS= read -r line; do
  [ -n "$line" ] || continue
  f="${line%% *}"
  want="${line##* }"
  if [ ! -f "$ROOT/$f" ]; then
    problems+=("$f is gone since the page was generated")
  elif [ "$(sha256 < "$ROOT/$f")" != "$want" ]; then
    problems+=("$f changed since the page was generated")
  fi
done <<< "$(printf '%s\n' "$record" | awk '$1 == "source" { print $2, $3 }')"

if [ "${#problems[@]}" -gt 0 ]; then
  for p in "${problems[@]}"; do echo "::error::$p"; done
  echo "$PAGE_REL is stale. $FIX"
  exit 1
fi
echo "$PAGE_REL is up to date with $(printf '%s\n' "$actual_files" | grep -c .) reference.conf files."
