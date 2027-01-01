#!/usr/bin/env bash
# Runs every check of one built version of the new docs site (#3784), the ones pages.yml runs on the live Jekyll site,
# ported, plus the navigation check:
#
#   site/checks/run.sh <base> [--search guides|all]      e.g. site/checks/run.sh /next/ --search guides
#
#   titles and descriptions  scripts/check-doc-seo.sh --starlight
#   share cards              scripts/check-site-share-cards.sh --starlight (with the ref's project.yml)
#   sitemaps                 scripts/check-site-sitemaps.sh --starlight
#   links                    checks/links.ts: what the theme adds around the content (the content's own links, anchors
#                            and llm4s.org addresses are starlight-links-validator's, during the build)
#   navigation               checks/nav.ts: every page on a tab, but those the page map takes off
#   search (--search)        checks/search.ts: scripts/search-queries.tsv in the version's search box; `guides` leaves
#                            out the Scaladoc queries, for a build with no Scaladoc index merged in
#
# The version is read from $SITE_OUT/site<base> (default site/out/site/next/), its reports (ia.json, project.yml) from
# $SITE_OUT/reports<base>: build it first with site/build.sh. Every check runs even when one before it failed; exits 1
# when any failed, naming each, 2 on a usage error.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO="$(cd "$HERE/.." && pwd)"
BASE="${1:-}"
SEARCH=""
if [ "${2:-}" = "--search" ]; then
  SEARCH="${3:-}"
  [ "$SEARCH" = guides ] || [ "$SEARCH" = all ] || { echo "run.sh: --search must be guides or all" >&2; exit 2; }
elif [ $# -gt 1 ]; then
  echo "usage: site/checks/run.sh <base> [--search guides|all]" >&2
  exit 2
fi
if ! [[ "$BASE" =~ ^/([A-Za-z0-9._-]+/)+$ ]]; then
  echo "usage: site/checks/run.sh <base> [--search guides|all]   (base like /next/)" >&2
  exit 2
fi
OUT="${SITE_OUT:-$HERE/out}"
ROOT="$OUT/site"
REPORTS="$OUT/reports$BASE"
[ -d "$ROOT$BASE" ] || { echo "run.sh: $ROOT$BASE is not built: site/build.sh <ref> $BASE" >&2; exit 2; }

failed=()
check() { # name command...
  local name="$1" t0 t1
  shift
  echo "==> $name ($BASE)"
  t0=$(date +%s)
  if ! "$@"; then failed+=("$name"); fi
  t1=$(date +%s)
  echo "    $name: $((t1 - t0))s"
}

check "titles and descriptions" "$REPO/scripts/check-doc-seo.sh" --starlight "$ROOT" "$BASE"
check "share cards" "$REPO/scripts/check-site-share-cards.sh" --starlight "$ROOT" "$BASE" "$REPORTS/project.yml"
check "sitemaps" "$REPO/scripts/check-site-sitemaps.sh" --starlight "$ROOT" "$BASE"
check "links" node "$HERE/checks/links.ts" --root "$ROOT" --base "$BASE"
check "navigation" node "$HERE/checks/nav.ts" --root "$ROOT" --base "$BASE" --ia "$REPORTS/ia.json"
if [ -n "$SEARCH" ]; then
  check "search ($SEARCH)" node "$HERE/checks/search.ts" --root "$ROOT" --base "$BASE" --scope "$SEARCH"
fi

if [ "${#failed[@]}" -gt 0 ]; then
  for f in "${failed[@]}"; do echo "FAILED: $f ($BASE)" >&2; done
  exit 1
fi
echo "All checks of $BASE pass."
