#!/usr/bin/env bash
# Checks the state of every cited issue and keeps one tracking issue up to date with the pages that have drifted
# (#3714). It files or updates the issue when a page is stale, and closes it when none is. CI runs it when an issue is
# closed or reopened, and weekly (.github/workflows/docs-cited-issues.yml).
#
# A reopened issue that a page links without listing may be described there as done. Its number (REOPENED) files the
# tracking issue, which records it and stays open while the issue is open and still unlisted.
#
# Usage: scripts/report-cited-issues-drift.sh [page.md ...]
#   GH, REPO, DOCS_ROOT   as in scripts/check-cited-issues.sh
#   REOPENED              the number of the issue just reopened, if any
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

# Reopened issues to report: the new one, and those the tracking issue already records.
recorded=""
if [ -n "$existing" ]; then
  old="$("$GH" issue view "$existing" --repo "$REPO" --json body --jq .body)"
  recorded="$(sed -nE 's/.*<!-- reopened:([0-9 ]*)-->.*/\1/p' <<< "$old")"
fi
reopened=""
review=""
if grep -q '^Could not check: links to unlisted' <<< "$report"; then
  # Nothing is known about unlisted links. With no drift to report, leave the tracking issue as it is, and fail the run
  # if a reopened issue went unchecked. Otherwise keep what it records.
  if [ "$code" -eq 0 ]; then
    [ -z "${REOPENED:-}" ] || exit 2
    [ -z "${recorded// /}" ] || exit 0
  fi
  for n in $(printf '%s\n' $recorded ${REOPENED:-} | sort -un); do
    reopened+="$n "
    review+="- #$n: the pages linking it could not be checked"$'\n'
  done
else
  for n in $(printf '%s\n' $recorded ${REOPENED:-} | sort -un); do
    lines="$(grep -E "^NOTE: .* links open issue #$n without" <<< "$report" | sed 's/^NOTE: /- /' || true)"
    [ -z "$lines" ] || { reopened+="$n "; review+="$lines"$'\n'; }
  done
fi

if [ "$code" -eq 0 ] && [ -z "$reopened" ]; then
  [ -z "$existing" ] ||
    "$GH" issue close "$existing" --repo "$REPO" --comment "Every cited issue is in the state its pages say."
  exit 0
fi

# Who closed each drifted issue, and why: "not planned" needs a different rewrite from "completed".
details=""
for n in $(grep -oE 'cites #[0-9]+ as open' <<< "$report" | grep -oE '[0-9]+' | sort -un); do
  line="$("$GH" api "repos/$REPO/issues/$n" \
    --jq 'if .state == "closed" then "closed as \(.state_reason // "unknown") by \(.closed_by.login // "unknown")" else "open (reopened or never closed)" end')" ||
    line="details could not be read"
  details+="- #$n: $line"$'\n'
done

body="These pages may no longer match their issues."
if [ "$code" -ne 0 ]; then
  body+="$(printf '\n\nUpdate each page and its front matter.\n\n```\n%s\n```\n\n%s' \
    "$(grep '^ERROR: ' <<< "$report" | sed 's/^ERROR: //')" "$details")"
fi
[ -z "$reopened" ] ||
  body+=$'\n\nReopened issues. Check that these pages do not describe them as done (list them in cites_open_issues if "not yet"):\n\n'"$review"$'\n'"<!-- reopened: $reopened-->"

# The advisory list, cut short to stay within GitHub's limit on an issue's length.
notes="$(grep '^NOTE: ' <<< "$report" | sed 's/^NOTE: /- /' | head -100 || true)"
[ -z "$notes" ] || body+=$'\n\nOpen issues linked but not listed (advisory, nothing to fix unless the page says "not yet"):\n\n'"$notes"

if [ -n "$existing" ]; then
  "$GH" issue edit "$existing" --repo "$REPO" --body "$body"
else
  "$GH" issue create --repo "$REPO" --title "$TITLE" --body "$body"
fi
