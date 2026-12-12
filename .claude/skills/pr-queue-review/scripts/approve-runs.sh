#!/bin/bash
# usage: bash approve-runs.sh PR FULL_HEAD_SHA
# Approves the fork workflow runs (status action_required) of a reviewed first-time contributor's PR, so its CI
# starts. Only when: the PR is open and not a draft, its head is still the reviewed SHA (checked before and after
# reading the diff), the current gh user has an approving review on that SHA (another account's approval does not
# count), and its diff touches nothing that changes what CI runs or can reach:
#   - folders: .github/, .claude/, project/, scripts/, hooks/, .mvn/, gradle/
#   - build and launcher files: *.sbt, .sbtopts, .jvmopts, Dockerfile*, *.gradle(.kts), pom.xml, gradlew*, mvnw*
#   - npm manifests and lockfiles (CI runs npm ci, which runs dependency install scripts): package.json,
#     package-lock.json, npm-shrinkwrap.json, yarn.lock, pnpm-lock.yaml
#   - executables and classpath entries: *.sh, *.py, *.js, *.mjs, *.cjs, *.ts, *.bat, *.cmd, *.ps1, *.jar
# Anything else is for the user to approve. Fails closed on any query error.
set -uo pipefail
[ $# -eq 2 ] || { echo "usage: approve-runs.sh PR SHA"; exit 2; }
n=$1; sha=$2
[[ $n =~ ^[0-9]+$ ]] || { echo "bad PR number: $n"; exit 2; }
[[ $sha =~ ^[0-9a-f]{40}$ ]] || { echo "need the full 40-character head SHA: $sha"; exit 2; }

# The PR is open, not a draft, and its head is the reviewed SHA.
check_head() {
  local info head state draft
  info=$(gh pr view "$n" --json headRefOid,isDraft,state --jq '"\(.headRefOid)\t\(.state)\t\(.isDraft)"' 2>/dev/null) \
    || { echo "SKIP #$n: could not read the PR"; return 1; }
  IFS=$'\t' read -r head state draft <<<"$info"
  [ "$state" = OPEN ] || { echo "SKIP #$n: $state"; return 1; }
  [ "$draft" = false ] || { echo "SKIP #$n: draft"; return 1; }
  [ "$head" = "$sha" ] || { echo "SKIP #$n: head moved to $head"; return 1; }
}
check_head || exit 1

me=$(gh api user --jq .login 2>/dev/null) && [ -n "$me" ] || { echo "SKIP #$n: could not read the gh user"; exit 1; }
# One output line per matching review, whatever the page count: --paginate applies --jq to each page separately.
approvals=$(gh api "repos/llm4s/llm4s/pulls/$n/reviews?per_page=100" --paginate \
              --jq ".[]|select(.state==\"APPROVED\" and .commit_id==\"$sha\" and .user.login==\"$me\")|.id" 2>/dev/null) \
  || { echo "SKIP #$n: could not read the reviews"; exit 1; }
[ -n "$approvals" ] || { echo "SKIP #$n: no approving review by $me on ${sha:0:9}; review it first"; exit 1; }

files=$(gh api "repos/llm4s/llm4s/pulls/$n/files?per_page=100" --paginate \
          --jq '.[]|.filename, (.previous_filename // empty)' 2>/dev/null) \
  || { echo "SKIP #$n: could not read the changed files"; exit 1; }
[ -n "$files" ] || { echo "SKIP #$n: no changed files reported"; exit 1; }
# The file list is the head's at the time of the call: a push since the first check would make it another commit's.
check_head || exit 1
risky=$(printf '%s\n' "$files" | grep -E \
  -e '^(\.github|\.claude|project|scripts|hooks|\.mvn|gradle)/' \
  -e '(^|/)[^/]*\.sbt$' \
  -e '(^|/)(\.sbtopts|\.jvmopts|pom\.xml|Dockerfile[^/]*|[^/]*\.gradle(\.kts)?|gradlew[^/]*|mvnw[^/]*)$' \
  -e '(^|/)(package\.json|package-lock\.json|npm-shrinkwrap\.json|yarn\.lock|pnpm-lock\.yaml)$' \
  -e '\.(sh|py|js|mjs|cjs|ts|bat|cmd|ps1|jar)$' | paste -sd' ' -)
[ -z "$risky" ] || { echo "SKIP #$n: touches CI, build or script files ($risky): the user approves this run"; exit 1; }

runs=$(gh api "repos/llm4s/llm4s/actions/runs?head_sha=$sha&status=action_required&per_page=50" \
         --jq '.workflow_runs[]|select(.event=="pull_request")|"\(.id)\t\(.name)"' 2>/dev/null) \
  || { echo "SKIP #$n: could not list the runs"; exit 1; }
[ -n "$runs" ] || { echo "#$n: no run awaits approval on ${sha:0:9}"; exit 0; }
ok=0; fail=0
while IFS=$'\t' read -r id name; do
  if gh api -X POST "repos/llm4s/llm4s/actions/runs/$id/approve" >/dev/null 2>&1; then ok=$((ok+1)); else fail=$((fail+1)); echo "FAIL #$n: could not approve run $id ($name)"; fi
done <<<"$runs"
echo "#$n: approved $ok run(s) on ${sha:0:9}"
[ "$fail" -eq 0 ]
