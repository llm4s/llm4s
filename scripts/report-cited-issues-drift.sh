#!/usr/bin/env bash
# Checks the state of every cited issue and keeps one tracking issue up to date with the pages that have drifted
# (#3714). It files or updates the issue when a page is stale, and closes it when none is. CI runs it when an issue is
# closed or reopened, and weekly (.github/workflows/docs-cited-issues.yml).
#
# Usage: scripts/report-cited-issues-drift.sh [page.md ...]
#   GH, REPO, DOCS_ROOT   as in scripts/check-cited-issues.sh
set -euo pipefail

GH="${GH:-gh}"
REPO="${REPO:-llm4s/llm4s}"
TITLE="Docs pages cite issues whose state has changed"
CHECK="$(dirname "${BASH_SOURCE[0]}")/check-cited-issues.sh"

code=0
report="$(GH="$GH" REPO="$REPO" "$CHECK" "$@" 2>&1)" || code=$?
printf '%s\n' "$report"
# Anything but "passed" or "found problems" means nothing was checked: leave the tracking issue as it is.
[ "$code" -le 1 ] || exit "$code"

existing="$("$GH" issue list --repo "$REPO" --state open --search "\"$TITLE\" in:title" --json number,title \
  --jq "[.[] | select(.title == \"$TITLE\")][0].number // empty")"

if [ "$code" -eq 0 ]; then
  [ -z "$existing" ] ||
    "$GH" issue close "$existing" --repo "$REPO" --comment "Every cited issue is in the state its pages say."
  exit 0
fi

# Who closed each drifted issue, and why: "not planned" needs a different rewrite from "completed".
details=""
for n in $(grep -oE 'cites #[0-9]+ as (open|closed)' <<< "$report" | grep -oE '[0-9]+' | sort -un); do
  line="$("$GH" api "repos/$REPO/issues/$n" \
    --jq 'if .state == "closed" then "closed as \(.state_reason // "unknown") by \(.closed_by.login // "unknown")" else "open (reopened or never closed)" end')" ||
    line="details could not be read"
  details+="- #$n: $line"$'\n'
done

body="$(printf 'These pages no longer match their issues. Update each page and its front matter.\n\n```\n%s\n```\n\n%s' \
  "$(grep '^ERROR: ' <<< "$report" | sed 's/^ERROR: //')" "$details")"

if [ -n "$existing" ]; then
  "$GH" issue edit "$existing" --repo "$REPO" --body "$body"
else
  "$GH" issue create --repo "$REPO" --title "$TITLE" --body "$body"
fi
