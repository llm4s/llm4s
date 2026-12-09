---
name: pr-queue-review
description: Use when asked to triage, review or go through the open llm4s pull requests ("review the open PRs", "triage the PRs as previously", "check the PR queue"), including re-reviewing PRs whose authors pushed after changes were requested, and approving, enqueuing or labelling them.
---

# PR queue review

Review every open PR that is new or updated since it was last reviewed. Approve and enqueue the correct, green ones. Request changes on the rest and label them `Awaiting updates`, so the GitHub list shows which PRs wait on their authors. Subagents read the code; the main session checks their findings, posts every review and does every enqueue.

## 1. List and bucket
`bash .claude/skills/pr-queue-review/scripts/triage.sh` prints one line per open PR: author, draft, review decision, labels, `ci=` (the newest CI run on the head SHA), head SHA, and `new=` (`yes` when the head moved since the latest change request, force-pushes included). The SHA shown is 9 characters: `enqueue.sh` needs the full one, `gh pr view N --json headRefOid -q .headRefOid`. Use `ci=`, never the status rollup: the rollup keeps the red "All Tests Pass" of a run made while the PR was a draft. `bash .claude/skills/epic-p0-sweep/scripts/queue.sh` shows what is already queued.

| Line | Bucket |
|---|---|
| `draft` | Skip. List under "no change". |
| `CHANGES_REQUESTED`, `new=no` | Waiting on the author. Skip. Add `Awaiting updates` if it is missing. |
| `CHANGES_REQUESTED`, `new=yes` | Re-review (§3). |
| `APPROVED` and in the queue | Skip, unless it left the queue (§4). |
| `APPROVED`, not queued, head unchanged since the approval | No new review: enqueue once `ci=success`. |
| `Awaiting updates` without `CHANGES_REQUESTED` | Check the PR's last review and comments: label left behind, or changes asked in a comment. Fix the label to match. |
| No decision, or `APPROVED` but not queued | Review (§2). |
| `ci=action_required` | A first-time contributor: CI waits on the user's workflow approval. Review anyway, building and testing locally. |
| `ci=failure` | Find the failing job (`gh run view ID --json jobs`, then `--log-failed`). Infra failure: rerun, review in parallel, and enqueue only once the rerun is green. Real failure: part of the review. |

## 2. Review through subagents
Group the PRs by size and area, run at most 4 `general-purpose` agents in the background, and start them all in one message. For example: small test-only PRs together, related fixes together, and one agent per large feature PR. Each brief gives:
- the PR numbers, titles, linked issues and CI state;
- what to check:
  - for a test PR: the tests cover the issue's items; the assertions fail if the code is broken (trace the issue's mutation); it is deterministic (no sleeps, wall clock or default locale/timezone, and it restores any `Locale.setDefault`); it follows conventions; no existing spec duplicates it;
  - for a fix: the issue's whole scope is covered (grep for what remains); behaviour is preserved; it does not overlap other open PRs;
  - for a change to a database-backed store: the Integration Tests job ran on the head rather than being skipped (its log names the suite); a concurrency test really sets up the interleaving it claims (its waits match only the statement they mean), checked by running it against the pre-fix code;
  - for a feature: correctness against the design record, `@Experimental`/`@Stable` on new public types, wire formats pinned by tests, a well-formed changelog fragment, docs;
  - for a first-time contributor: no workflow, build or script changes and no network calls; formatting and the touched specs run in a worktree;
- "Confirm each finding in the code, with a concrete failing input where possible. Do not post, comment, label or push. Use a git worktree under the scratchpad and remove it afterwards; leave the main checkout on `main`";
- the return contract: per PR, a verdict (APPROVE / NITS-ONLY / REQUEST CHANGES), the head SHA reviewed, what was run, and findings with file:line. For REQUEST CHANGES, a ready-to-post body in `<scratchpad>/r<N>.md` (specific and polite, with no `@` mentions).

## 3. Re-review
The brief adds:
- the earlier change request: `gh pr view N --json reviews --jq '.reviews[]|select(.state=="CHANGES_REQUESTED")|.body'`, plus inline comments from `gh api repos/llm4s/llm4s/pulls/N/comments`;
- the commits since that review;
- "For each point: addressed or not, with evidence. Run the new tests against the previously reviewed head: they must fail there. Scan the new commits for new breakage."

When the author has addressed everything, remove `Awaiting updates`.

## 4. Act on results
Before posting a REQUEST CHANGES, open the cited lines yourself and confirm the bug (`git fetch origin pull/N/head:refs/remotes/pr/N`, then `git show pr/N:<path>`). A subagent's finding is not yet a fact.

| Verdict | Action |
|---|---|
| APPROVE, CI green | The head must still equal the reviewed SHA, and DCO and the other required checks must pass (`ci=` covers only the CI workflow). On a re-review, remove `Awaiting updates`. `bash .claude/skills/pr-queue-review/scripts/approve-enqueue.sh N <full-sha> "<what was checked>"` does both checks, approves, and enqueues pinned to the SHA (`gh pr merge` is refused). For an approval without an enqueue, `gh pr review N --approve --body ...`. |
| NITS-ONLY | Approve and enqueue as above, with the nit in the approval body marked optional. Fixing it on the contributor's branch is also allowed: an agent makes the fix in a scratchpad worktree at the reviewed SHA, runs the touched suites, and commits signed off (`git commit -s`) without pushing; you push it to the fork. A push to a fork may be blocked: then ask the user, and never work around it. The push restarts CI: enqueue the new head once it is green. |
| APPROVE, `ci=action_required` or running | Approve now. Tell the user which workflow runs need approving. Never approve a workflow run yourself. Then wait for CI in the background, `bash .claude/skills/pr-queue-review/scripts/wait-ci.sh N...` with `run_in_background: true`, and enqueue when it reports success and the required checks pass; if the session ends first, list it under "Needs you". |
| REQUEST CHANGES | `gh pr review N --request-changes --body-file <scratchpad>/r<N>.md`, then `gh pr edit N --add-label "Awaiting updates"`. |
| A required check other than CI fails (`approve-enqueue.sh` or `wait-ci.sh` shows it) | Read the job log (`gh run view RUN --log-failed`). A tool failure such as TruffleHog exiting 125 with no detector output is infra: `gh run rerun RUN --failed`, then enqueue when it passes. A verified secret is a real finding: request changes, and tell the user at once. |
| Enqueue refused | Read the error: a required check not green on that head means waiting for (or rerunning) it. Never bypass a required check. |
| Left the queue, still OPEN | `gh run list --event merge_group` gives the cause. Infra: enqueue the same head again. Real failure, or a conflict: comment on the PR and treat it like a change request. |

Record any follow-up that has to wait until a PR merges (e.g. moving an issue to `cites_closed_issues`), and report it.

## 5. Report to the user
Use these sections, each with PR numbers and one line on why:
1. **Approved and in the queue**, with queue positions.
2. **Changes requested**, with the bug, its impact and the ask.
3. **Needs you**: workflow approvals, blocked pushes, decisions.
4. **No change**: waiting on authors, drafts.
5. **After merge**: the follow-ups recorded in §4.

## Common mistakes
- **Judging CI by the rollup.** A draft-time run leaves "All Tests Pass" red after a green rerun. Use `ci=` from `triage.sh`.
- **`set -- $var` to split values in zsh.** zsh does not word-split unquoted variables, so a head-SHA check built that way skips every PR. Run one `--jq` per value, or use bash.
- **Enqueuing without pinning the head.** An author can push between review and enqueue. `enqueue.sh` passes `expectedHeadOid`.
- **Posting a subagent's finding unchecked.** Read the cited lines first.
- **Re-reviewing a PR with `new=no`.** Nothing changed, and the author has not answered yet.
- **Forgetting the label.** Without `Awaiting updates`, PRs waiting on their authors look like PRs waiting on the maintainers.
