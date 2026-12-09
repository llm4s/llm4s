#!/bin/bash
# usage: bash approve-enqueue.sh PR FULL_HEAD_SHA "approval body"
# Approves and enqueues a reviewed PR, but only if its head is still the reviewed SHA and every
# required check (DCO, All Tests Pass, ...) passes on it. Otherwise prints SKIP and the reason.
set -uo pipefail
n=$1; sha=$2; body=$3
here=$(cd "$(dirname "$0")" && pwd)
head=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null)
[ "$head" = "$sha" ] || { echo "SKIP #$n: head moved to $head"; exit 1; }
bad=$(gh pr checks "$n" --required 2>/dev/null | awk -F'\t' '$2!="pass"{print $1"="$2}' | paste -sd' ' -)
[ -z "$bad" ] || { echo "SKIP #$n: required checks not passing: $bad"; exit 1; }
gh pr review "$n" --approve --body "$body" >/dev/null 2>&1 || { echo "FAIL #$n: approve refused"; exit 1; }
echo -n "approved #$n; queued "
bash "$here/../../epic-p0-sweep/scripts/enqueue.sh" "$n" "$sha" 2>&1 | grep -v -e "^hint:" -e "^    gh event" -e "^  - "
