#!/bin/bash
# usage: bash approve-enqueue.sh PR FULL_HEAD_SHA patch|minor "approval body"
# Approves and enqueues a reviewed PR, but only if it is open and not a draft, its head is still the
# reviewed SHA, it carries no semver:major label, and every required check (DCO, All Tests Pass, ...)
# passes or is skipped on it. The approval is pinned to the reviewed commit. Sets the PR's semver
# label to the level the review assessed (docs/reference/release.md, "Merging after 1.0").
# A semver:major PR is never merged before 2.0, so "major" is refused. Fails closed on any query error.
set -uo pipefail
[ $# -eq 4 ] || { echo "usage: approve-enqueue.sh PR SHA patch|minor BODY"; exit 2; }
n=$1; sha=$2; level=$3; body=$4
[[ $n =~ ^[0-9]+$ ]] || { echo "bad PR number: $n"; exit 2; }
[[ $sha =~ ^[0-9a-f]{40}$ ]] || { echo "need the full 40-character head SHA: $sha"; exit 2; }
case "$level" in
  patch|minor) ;;
  major) echo "REFUSED #$n: semver:major is not merged before 2.0; label it and request changes (avoid the break) instead"; exit 1 ;;
  *) echo "level must be patch or minor: $level"; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd)

info=$(gh pr view "$n" --json headRefOid,labels,isDraft,state \
         --jq '"\(.headRefOid)\t\(.state)\t\(.isDraft)\t\([.labels[].name]|join(","))"' 2>/dev/null) \
  || { echo "SKIP #$n: could not read the PR"; exit 1; }
IFS=$'\t' read -r head state draft labels <<<"$info"
[ "$state" = OPEN ] || { echo "SKIP #$n: $state"; exit 1; }
[ "$draft" = false ] || { echo "SKIP #$n: draft"; exit 1; }
[ "$head" = "$sha" ] || { echo "SKIP #$n: head moved to $head"; exit 1; }
case ",$labels," in *",semver:major,"*) echo "SKIP #$n: labelled semver:major"; exit 1 ;; esac

# Fail closed: a failed query, or no required checks at all, is not "everything passed".
# GitHub counts a skipped required check as satisfied.
checks=$(gh pr checks "$n" --required --json name,bucket --jq '.[]|"\(.name)=\(.bucket)"' 2>/dev/null) \
  || { echo "SKIP #$n: could not read the required checks"; exit 1; }
[ -n "$checks" ] || { echo "SKIP #$n: no required checks reported"; exit 1; }
bad=$(printf '%s\n' "$checks" | grep -v -e '=pass$' -e '=skipping$' | paste -sd' ' -)
[ -z "$bad" ] || { echo "SKIP #$n: required checks not passing: $bad"; exit 1; }

# Approve the reviewed commit itself, so a push after the check above cannot inherit the approval.
gh api "repos/llm4s/llm4s/pulls/$n/reviews" -f event=APPROVE -f commit_id="$sha" -f body="$body" >/dev/null 2>&1 \
  || { echo "FAIL #$n: approve refused"; exit 1; }
for other in patch minor; do
  if [ "$other" != "$level" ]; then
    case ",$labels," in *",semver:$other,"*)
      gh pr edit "$n" --remove-label "semver:$other" >/dev/null 2>&1 || { echo "FAIL #$n: approved, but could not remove semver:$other"; exit 1; } ;;
    esac
  fi
done
gh pr edit "$n" --add-label "semver:$level" >/dev/null 2>&1 || { echo "FAIL #$n: approved, but could not label semver:$level"; exit 1; }
out=$(bash "$here/../../epic-p0-sweep/scripts/enqueue.sh" "$n" "$sha" 2>&1) \
  || { echo "FAIL #$n: approved and labelled semver:$level, but the enqueue was refused: $(printf '%s' "$out" | grep -v -e '^hint:' -e '^    ' -e '^  - ' | tail -2)"; exit 1; }
echo "approved #$n (semver:$level); queued $(printf '%s' "$out" | tail -1)"
