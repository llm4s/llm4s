#!/usr/bin/env bash
# #3780 spike: build each candidate framework once per git ref, each ref into its own folder.
#
#   site-spike/build.sh [starlight|docusaurus|zensical ...]
#
# THROWAWAY PROTOTYPE: never merge this folder. Setup, all project-local:
#   python3 -m venv site-spike/.venv && site-spike/.venv/bin/pip install -r site-spike/requirements.txt
#   npm install --prefix site-spike/starlight; npm install --prefix site-spike/docusaurus
#   npm install --prefix site-spike/search-eval   # search and version-menu checks, run in the system Chrome
#
# For every (ref, version) below it extracts docs/ at that ref with `git archive` (the docs tree is never copied
# into the repository), converts the spike pages with convert.py, and builds the framework with its base path set to
# /<version>/. out/<framework>/versions.json lists the versions (mike's format, plus a url), and out/<framework>/index.html
# sends readers to the default version. Timings go to out/timings.tsv.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(git -C "$HERE" rev-parse --show-toplevel)"
WORK="$HERE/.work"
OUT="${SPIKE_OUT:-$HERE/out}"   # SPIKE_OUT, SPIKE_PAGES and SPIKE_VERSIONS override, for the full-size timing run
read -r -a VERSIONS <<<"${SPIKE_VERSIONS:-docs-1.1-preview:1.1 origin/main:next}"
DEFAULT=1.1
FLAVORS=("${@:-starlight docusaurus zensical}")
read -r -a FLAVORS <<<"${FLAVORS[*]}"
mkdir -p "$WORK" "$OUT"
export SPIKE_TMP="$WORK"
PY="$HERE/.venv/bin/python"

now() { python3 -c 'import time; print(time.time())'; }

for spec in "${VERSIONS[@]}"; do
  ref="${spec%%:*}"; ver="${spec##*:}"
  rm -rf "$WORK/$ver" && mkdir -p "$WORK/$ver"
  git -C "$ROOT" archive "$ref" docs | tar -x -C "$WORK/$ver"
  for fw in "${FLAVORS[@]}"; do
    case "$fw" in
      starlight) content="$HERE/starlight/src/content/docs" ;;
      docusaurus) content="$HERE/docusaurus/docs" ;;
      zensical) content="$HERE/zensical/docs" ;;
    esac
    rm -rf "$content" && mkdir -p "$content"
    "$PY" "$HERE/convert.py" --flavor "$fw" --src "$WORK/$ver/docs" --out "$content" --base "/$ver/" --pages "${SPIKE_PAGES:-$HERE/pages.tsv}" \
      2>"$OUT/convert-$fw-$ver.log"
    dest="$OUT/$fw/$ver"
    rm -rf "$dest" && mkdir -p "$(dirname "$dest")"
    t0=$(now)
    case "$fw" in
      starlight)
        (cd "$HERE/starlight" && DOCS_BASE="/$ver/" DOCS_VERSION="$ver" OUT_DIR="$dest" npx astro build >"$OUT/build-$fw-$ver.log" 2>&1) ;;
      docusaurus)
        (cd "$HERE/docusaurus" && rm -rf .docusaurus && DOCS_BASE="/$ver/" DOCS_VERSION="$ver" \
          npx docusaurus build --out-dir "$dest" >"$OUT/build-$fw-$ver.log" 2>&1) ;;
      zensical)
        sed -e "s#@BASE@#/$ver/#g" -e "s#@VERSION@#$ver#g" "$HERE/zensical/mkdocs.template.yml" >"$HERE/zensical/mkdocs.yml"
        "$PY" "$HERE/zensical/nav.py" "$HERE/zensical/spike-nav.json" >>"$HERE/zensical/mkdocs.yml"
        (cd "$HERE/zensical" && rm -rf .cache && "$HERE/.venv/bin/zensical" build -f mkdocs.yml >"$OUT/build-$fw-$ver.log" 2>&1)
        mv "$HERE/zensical/site" "$dest" ;;
    esac
    t1=$(now)
    printf '%s\t%s\t%.1f\n' "$fw" "$ver" "$(echo "$t1 - $t0" | bc)" | tee -a "$OUT/timings.tsv"
  done
done

for fw in "${FLAVORS[@]}"; do
  cat >"$OUT/$fw/versions.json" <<EOF
[
  {"version": "next", "title": "next (main)", "aliases": [], "url": "/next/"},
  {"version": "1.1", "title": "1.1 (preview)", "aliases": ["latest"], "url": "/1.1/"}
]
EOF
  printf '<!doctype html><meta http-equiv="refresh" content="0; url=/%s/"><link rel="canonical" href="/%s/">\n' \
    "$DEFAULT" "$DEFAULT" >"$OUT/$fw/index.html"
done
