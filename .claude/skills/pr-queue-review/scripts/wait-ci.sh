#!/bin/bash
# usage: bash wait-ci.sh PR [PR...]    (run with run_in_background: true)
# Waits until the newest CI-workflow run on each PR's current head has completed, then prints
# the conclusion and the PR's required checks, ready for the enqueue decision. Polls every 60 s.
set -uo pipefail
for n in "$@"; do
  h=$(gh pr view "$n" --json headRefOid --jq .headRefOid 2>/dev/null)
  until s=$(gh run list --commit "$h" --workflow CI --limit 5 --json status,conclusion,createdAt \
              --jq 'sort_by(.createdAt)|last|"\(.status) \(.conclusion)"' 2>/dev/null) && [ "${s%% *}" = completed ]; do
    sleep 60
  done
  echo "#$n $h CI=${s#* }"
  gh pr checks "$n" --required 2>/dev/null | awk -F'\t' '{print "  " $1 ": " $2}'
done
