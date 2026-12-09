#!/bin/bash
# usage: bash approve-enqueue.sh PR FULL_HEAD_SHA patch|minor "approval body"
# Approves and enqueues a reviewed PR, but only if its head is still the reviewed SHA and every
# required check (DCO, All Tests Pass, ...) passes on it. Sets the PR's semver label to the level
# the review assessed (docs/reference/release.md, "Merging after 1.0"), replacing any other.
# A semver:major PR is never merged before 2.0, so "major" is refused.
set -uo pipefail
n=$1; sha=$2; level=$3; body=$4
case "$level" in
  patch|minor) ;;
  major) echo "REFUSED #$n: semver:major is not merged before 2.0; label it and request changes (avoid the break) instead"; exit 1 ;;
  *) echo "usage: approve-enqueue.sh PR SHA patch|minor BODY"; exit 2 ;;
esac
here=$(cd "$(dirname "$0")" && pwd)
head=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null)
[ "$head" = "$sha" ] || { echo "SKIP #$n: head moved to $head"; exit 1; }
labels=$(gh pr view "$n" --json labels --jq '[.labels[].name]|join(",")' 2>/dev/null)
case ",$labels," in *",semver:major,"*) echo "SKIP #$n: labelled semver:major"; exit 1 ;; esac
# Fail closed: a failed query, or no required checks at all, is not "everything passed".
checks=$(gh pr checks "$n" --required --json name,bucket --jq '.[]|"\(.name)=\(.bucket)"' 2>/dev/null) \
  || { echo "SKIP #$n: could not read the required checks"; exit 1; }
[ -n "$checks" ] || { echo "SKIP #$n: no required checks reported"; exit 1; }
bad=$(printf '%s\n' "$checks" | grep -v '=pass$' | paste -sd' ' -)
[ -z "$bad" ] || { echo "SKIP #$n: required checks not passing: $bad"; exit 1; }
for other in patch minor; do
  [ "$other" = "$level" ] || case ",$labels," in *",semver:$other,"*) gh pr edit "$n" --remove-label "semver:$other" >/dev/null 2>&1 ;; esac
done
gh pr edit "$n" --add-label "semver:$level" >/dev/null 2>&1 || { echo "FAIL #$n: could not label"; exit 1; }
gh pr review "$n" --approve --body "$body" >/dev/null 2>&1 || { echo "FAIL #$n: approve refused"; exit 1; }
echo -n "approved #$n (semver:$level); queued "
bash "$here/../../epic-p0-sweep/scripts/enqueue.sh" "$n" "$sha" 2>&1 | grep -v -e "^hint:" -e "^    gh event" -e "^  - "
