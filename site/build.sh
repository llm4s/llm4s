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
#   out/reports<base>            conversion-report.md and .json: every page converted, skipped by the manifest, or failed;
#                                path-map.json: each page's source and URLs; ia.json and project.yml for checks/run.sh
#   out/reports<base>build.log   Astro's log, with starlight-links-validator's report
#
# Fails when a page fails to convert (Liquid that does not render or is left in the output, a link that resolves to
# nothing, a landing page missing from convert/manifest.yml) or when Astro fails, which includes any broken internal
# link or anchor. Versions are built one at a time: each build replaces src/content/docs.
#
# Deletions: build.sh deletes only through convert/src/remove.ts (safeRemove: the target must resolve, symbolic links
# followed, strictly inside the folder named with it): .work/<name> inside .work/, and out/site<base> inside out/site/.
# The converter deletes src/content/docs and empties public/ (but public/site/) the same way, after checking that no
# output equals or contains docs/ or another output. Astro empties its outDir, which is out/site<base>.
set -euo pipefail

if [ $# -ne 2 ]; then
  echo "usage: site/build.sh <ref|.> <base>   (base like /next/ or /1.1/)" >&2
  exit 2
fi
REF="$1"
BASE="$2"
# The base names folders that are deleted and rewritten, so it is checked before any filesystem work: one or more
# segments of [A-Za-z0-9._-], none of them only dots, each between slashes. No empty base, no `/`, no `.` or `..`.
if ! [[ "$BASE" =~ ^/([A-Za-z0-9._-]+/)+$ ]] || [[ "$BASE" =~ /\.+/ ]]; then
  echo "build.sh: base must be /<segment>/.../ with segments of [A-Za-z0-9._-] that are not only dots: '$BASE'" >&2
  exit 2
fi

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# SITE_OUT moves the output root (tests use a temporary one); by default site/out. A relative SITE_OUT is relative to
# the caller's directory: made absolute here, once, before anything is derived from it (the script cds to site/ later).
OUT="${SITE_OUT:-$HERE/out}"
case "$OUT" in
  /*) ;;
  *) OUT="$PWD/$OUT" ;;
esac
OUT="$(node -e 'process.stdout.write(require("node:path").resolve(process.argv[1]))' "$OUT")"
# The built version is deleted before each build: it must resolve strictly inside $OUT/site.
DEST="$(node -e '
  const path = require("node:path");
  const root = path.resolve(process.argv[1], "site");
  const dest = path.resolve(root, "." + process.argv[2]);
  const rel = path.relative(root, dest);
  if (rel === "" || rel === ".." || rel.startsWith(".." + path.sep) || path.isAbsolute(rel)) process.exit(1);
  process.stdout.write(dest + "/");
' "$OUT" "$BASE")" || { echo "build.sh: base '$BASE' does not resolve inside $OUT/site" >&2; exit 2; }
ROOT="$(git -C "$HERE" rev-parse --show-toplevel)"
NAME="${BASE#/}"; NAME="${NAME%/}"; NAME="${NAME//\//-}"
WORK="$HERE/.work/$NAME"
REPORTS="$OUT/reports$BASE"
if [ "${SITE_DRY_RUN:-}" = "1" ]; then
  # For the tests: the paths this run would use, and nothing done.
  printf 'OUT=%s\nDEST=%s\nREPORTS=%s\n' "$OUT" "$DEST" "$REPORTS"
  exit 0
fi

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
  node convert/src/remove.ts "$WORK" "$HERE/.work" || exit 2
  mkdir -p "$WORK"
  git -C "$ROOT" archive "$REF" docs | tar -x -C "$WORK"
  SRC="$WORK/docs"
  LABEL="$REF ($(git -C "$ROOT" rev-parse --short "$REF^{commit}"))"
  # The home page's GitHub numbers are the day's, not the ref's (pages.yml refreshes them before the build).
  if [ -n "${SITE_STATS:-}" ] && [ -f "$SITE_STATS" ]; then cp "$SITE_STATS" "$SRC/_data/stats.yml"; fi
fi

# Edit links ("Edit page" -> github.com/llm4s/llm4s/edit/main/docs/<file>) only in the build of main: the ref is `main`
# or `origin/main`, or its commit is origin/main's (CI's push to main builds HEAD). Any other ref (a tag such as
# docs-1.1-preview or v1.1.0, a pull request's merge commit, `.`) gets none: its pages may differ from main's sources.
EDIT_LINKS=no
if [ "$REF" = "main" ] || [ "$REF" = "origin/main" ]; then
  EDIT_LINKS=yes
elif [ "$REF" != "." ] && main_commit="$(git -C "$ROOT" rev-parse --verify -q "origin/main^{commit}")" \
  && [ "$(git -C "$ROOT" rev-parse "$REF^{commit}")" = "$main_commit" ]; then
  EDIT_LINKS=yes
fi
# The page map (ia/page-map.json, #3782) is checked strictly only in the build of main, the same test as the edit links:
# a page with no row, or a row naming no page, fails it. An older ref is placed leniently (ia/topics.ts) and its
# differences reported as warnings, since the map follows main. SITE_STRICT_MAP=yes forces the strict check: the
# workflow sets it for a pull request, whose docs/ is about to become main's.
STRICT_MAP="${SITE_STRICT_MAP:-$EDIT_LINKS}"
t1=$(ms)

mkdir -p "$REPORTS"
convert_status=0
# The release this version documents, for the "New in" labels of pages whose `since` is newer (#3779): a release tag's
# own version (v1.1.0), since a tag's committed _data/project.yml may still name the release before it; for any other
# ref the converter reads latest_release from that project.yml.
RELEASE_ARGS=()
if [[ "$REF" =~ ^v([0-9]+\.[0-9]+\.[0-9]+)$ ]]; then RELEASE_ARGS=(--release "${BASH_REMATCH[1]}"); fi
node convert/src/cli.ts --src "$SRC" --base "$BASE" --ref "$LABEL" --report-dir "$REPORTS" --edit-links "$EDIT_LINKS" \
  ${RELEASE_ARGS[@]+"${RELEASE_ARGS[@]}"} || convert_status=$?
t2=$(ms)
if [ "$convert_status" -ne 0 ]; then
  echo "build.sh: conversion of $LABEL failed; see ${REPORTS}conversion-report.md" >&2
  exit "$convert_status"
fi
# The pages the manifest skips, built from the same docs/ by the scaffold (#3782): the home, landing and community pages.
node landing/render.ts --src "$SRC" --base "$BASE" --edit-links "$EDIT_LINKS" || {
  echo "build.sh: the hand-built pages of $LABEL failed" >&2
  exit 1
}

node convert/src/remove.ts "$DEST" "$OUT/site" || exit 2
mkdir -p "$(dirname "$DEST")"
build_status=0
DOCS_BASE="$BASE" OUT_DIR="$DEST" DOCS_STRICT_MAP="$STRICT_MAP" npx astro build >"${REPORTS}build.log" 2>&1 || build_status=$?
t3=$(ms)
if [ "$build_status" -ne 0 ]; then
  # starlight-links-validator's report, or the error that stopped the build
  grep -vE '^\s*[0-9:]+ +(├─|└─)|\[build\] (✓|Building|Collecting)|^\s*$' "${REPORTS}build.log" | tail -60 >&2
  echo "build.sh: astro build of $LABEL failed; full log in ${REPORTS}build.log" >&2
  exit "$build_status"
fi

# The hand-built pages' scripts reach the built HTML untouched (landing/check-scripts.ts).
node landing/check-scripts.ts "$DEST" || { echo "build.sh: a script of the hand-built pages of $LABEL was changed" >&2; exit 1; }
# What the checks of the built version read (checks/run.sh, #3784), beside the conversion report and path-map.json: the
# tabs and the pages off them (ia.json), and the ref's project.yml, whose latest_release the home page states.
cp src/generated/ia.json "${REPORTS}ia.json"
if [ -f "$SRC/_data/project.yml" ]; then cp "$SRC/_data/project.yml" "${REPORTS}project.yml"; fi
map_warnings=$(grep -c '^\[page-map\] ' "${REPORTS}build.log" || true)
if [ "$map_warnings" -gt 0 ]; then
  echo "page map (strict: $STRICT_MAP): $map_warnings warning(s), in ${REPORTS}build.log:"
  grep '^\[page-map\] ' "${REPORTS}build.log" | head -20
fi
pages=$(find "$DEST" -name '*.html' | wc -l | tr -d ' ')
printf 'built %s into %s (edit links: %s, strict page map: %s): %s HTML files. extract %ss, convert %ss, astro build %ss, total %ss\n' \
  "$LABEL" "$BASE" "$EDIT_LINKS" "$STRICT_MAP" "$pages" "$(secs "$t0" "$t1")" "$(secs "$t1" "$t2")" "$(secs "$t2" "$t3")" "$(secs "$t0" "$t3")"
