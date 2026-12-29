#!/bin/bash
# usage: bash triage.sh
# One line per open PR, tab-separated:
#   number author draft|ready updated reviewDecision labels ci head new-commits title
# ci    = conclusion of the newest CI-workflow run on the head SHA, not the rollup.
#         The rollup keeps the failed "All Tests Pass" of a run made while the PR was a draft
#         ("A draft pull request is not tested"), so it shows red on PRs that are green.
#         action_required = a first-time contributor's run waiting for a maintainer's workflow approval.
# new   = yes when the head differs from the commit the latest CHANGES_REQUESTED review was on (catches force-pushes); - when none.
# Then one line per open private security report (they show in neither the issue list nor the PR list):
#   SECURITY id triage|draft severity reporter created updated title
# triage = waiting for a maintainer's answer; draft = accepted, or opened by us, and not yet published.
set -uo pipefail
gh pr list --state open --limit 100 \
  --json number,author,isDraft,reviewDecision,labels,headRefOid,updatedAt,title \
  --jq '.[] | [.number, .author.login, (if .isDraft then "draft" else "ready" end), .updatedAt[0:10], (if (.reviewDecision // "") == "" then "-" else .reviewDecision end), (([.labels[].name]|join(",")) | if .=="" then "-" else . end), .headRefOid, .title[0:70]] | @tsv' |
while IFS=$'\t' read -r n author draft updated decision labels head title; do
  ci=$(gh run list --commit "$head" --workflow CI --limit 5 --json status,conclusion,createdAt \
        --jq 'sort_by(.createdAt)|last|if .==null then "none" elif .status=="completed" then .conclusion else .status end')
  new="-"
  if [ "$decision" = "CHANGES_REQUESTED" ]; then
    reviewed=$(gh pr view "$n" --json reviews --jq '[.reviews[]|select(.state=="CHANGES_REQUESTED")]|sort_by(.submittedAt)|last|.commit.oid' 2>/dev/null)
    if [ "$reviewed" = "$head" ]; then new="no"; else new="yes(was ${reviewed:0:9})"; fi
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\tci=%s\t%s\tnew=%s\t%s\n' "$n" "$author" "$draft" "$updated" "$decision" "$labels" "$ci" "${head:0:9}" "$new" "$title"
done

for state in triage draft; do
  gh api --paginate "repos/llm4s/llm4s/security-advisories?state=$state&per_page=100" \
    --jq '.[] | ["SECURITY", .ghsa_id, .state, (.severity // "-"), (.author.login // "-"), .created_at[0:10], .updated_at[0:10], .summary] | @tsv' ||
    { echo "SECURITY: could not list the $state reports (needs security access to the repository): check them by hand"; exit 1; }
done
