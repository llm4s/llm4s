#!/usr/bin/env bash
# Converts docs/ at one git ref and builds it as one version of the docs site (#3781, part of #3770).
#
#   site/build.sh <ref> <base>        e.g. site/build.sh docs-1.1-preview /1.1/    site/build.sh origin/main /next/
#
# The ref's docs/ is read with `git archive`, so no copy of docs/ is ever written into the repository; `.` reads the
# working tree's docs/ instead (local editing). The converter writes the content collection (src/content/docs, git
# ignored) and its report, then Astro builds the version with that base. Outputs, all under site/out/ (git ignored):
#
#   out/site<base>               the built version, e.g. out/site/next/
#   out/reports<base>            conversion-report.md and .json: every page converted, skipped by the manifest, or failed
#   out/reports<base>build.log   Astro's log, with starlight-links-validator's report
#
# Fails when a page fails to convert (Liquid that does not render or is left in the output, a link that resolves to
# nothing, a landing page missing from convert/manifest.yml) or when Astro fails, which includes any broken internal
# link or anchor. Versions are built one at a time: each build replaces src/content/docs.
set -euo pipefail

if [ $# -ne 2 ]; then
  echo "usage: site/build.sh <ref|.> <base>   (base like /next/ or /1.1/)" >&2
  exit 2
fi
REF="$1"
BASE="$2"
case "$BASE" in
  /*/) ;;
  *) echo "build.sh: base must start and end with /: $BASE" >&2; exit 2 ;;
esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(git -C "$HERE" rev-parse --show-toplevel)"
NAME="${BASE#/}"; NAME="${NAME%/}"; NAME="${NAME//\//-}"
WORK="$HERE/.work/$NAME"
REPORTS="$HERE/out/reports$BASE"
DEST="$HERE/out/site$BASE"

ms() { node -e 'process.stdout.write(String(Date.now()))'; }
secs() { node -e "process.stdout.write(((${2} - ${1}) / 1000).toFixed(1))"; }

cd "$HERE"
if [ ! -d node_modules ]; then
  npm ci --no-audit --no-fund
fi

t0=$(ms)
if [ "$REF" = "." ]; then
  SRC="$ROOT/docs"
  LABEL="working tree"
else
  rm -rf "$WORK" && mkdir -p "$WORK"
  git -C "$ROOT" archive "$REF" docs | tar -x -C "$WORK"
  SRC="$WORK/docs"
  LABEL="$REF ($(git -C "$ROOT" rev-parse --short "$REF^{commit}"))"
fi
t1=$(ms)

mkdir -p "$REPORTS"
convert_status=0
node convert/src/cli.ts --src "$SRC" --base "$BASE" --ref "$LABEL" --report-dir "$REPORTS" || convert_status=$?
t2=$(ms)
if [ "$convert_status" -ne 0 ]; then
  echo "build.sh: conversion of $LABEL failed; see ${REPORTS}conversion-report.md" >&2
  exit "$convert_status"
fi

rm -rf "$DEST" && mkdir -p "$(dirname "$DEST")"
build_status=0
DOCS_BASE="$BASE" OUT_DIR="$DEST" npx astro build >"${REPORTS}build.log" 2>&1 || build_status=$?
t3=$(ms)
if [ "$build_status" -ne 0 ]; then
  # starlight-links-validator's report, or the error that stopped the build
  grep -vE '^\s*[0-9:]+ +(├─|└─)|\[build\] (✓|Building|Collecting)|^\s*$' "${REPORTS}build.log" | tail -60 >&2
  echo "build.sh: astro build of $LABEL failed; full log in ${REPORTS}build.log" >&2
  exit "$build_status"
fi

pages=$(find "$DEST" -name '*.html' | wc -l | tr -d ' ')
printf 'built %s into %s: %s HTML files. extract %ss, convert %ss, astro build %ss, total %ss\n' \
  "$LABEL" "$BASE" "$pages" "$(secs "$t0" "$t1")" "$(secs "$t1" "$t2")" "$(secs "$t2" "$t3")" "$(secs "$t0" "$t3")"
