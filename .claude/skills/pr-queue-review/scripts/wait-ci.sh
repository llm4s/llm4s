#!/bin/bash
# usage: bash wait-ci.sh PR [PR...]    (run with run_in_background: true)
# Waits until the newest CI-workflow run on each PR's current head has completed, then prints the
# conclusion and the PR's required checks, ready for the enqueue decision. Polls every 60 s, for at
# most 90 minutes per PR. Reports, rather than waits on, a head with no CI run (e.g. a first-time
# contributor's run awaiting workflow approval shows as action_required), and a push during the wait.
set -uo pipefail
for n in "$@"; do
  h=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null)
  [[ $h =~ ^[0-9a-f]{40}$ ]] || { echo "#$n: could not read the head"; continue; }
  deadline=$(( $(date +%s) + 5400 )); s=""
  while :; do
    s=$(gh run list --commit "$h" --workflow CI --limit 5 --json status,conclusion,createdAt \
          --jq 'if length==0 then "none" else (sort_by(.createdAt)|last|"\(.status) \(.conclusion)") end' 2>/dev/null) || s="error"
    case "$s" in completed*|none|"action_required"*) break ;; esac
    now=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null)
    [ -z "$now" ] || [ "$now" = "$h" ] || { s="head moved to $now"; break; }
    [ "$(date +%s)" -lt "$deadline" ] || { s="timed out ($s)"; break; }
    sleep 60
  done
  echo "#$n $h CI=${s#completed }"
  gh pr checks "$n" --required --json name,bucket --jq '.[]|"  \(.name): \(.bucket)"' 2>/dev/null
done
