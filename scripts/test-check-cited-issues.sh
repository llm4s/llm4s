#!/usr/bin/env bash
# Tests for scripts/check-cited-issues.sh, with no network: a fake `gh` answers each issue's state from a fixture,
# and each way a page can fall out of step fails with a message naming it.
#
# Usage: scripts/test-check-cited-issues.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECK="$REPO_ROOT/scripts/check-cited-issues.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PASSED=0
FAILED=0

# A fake gh for `gh api graphql -f query=<q> --jq <filter>`: it builds the reply from states.txt (issue states) and
# closing.txt ("<number> <repo>" per issue the pull request closes), answering a missing number
# as GitHub does: null data, a NOT_FOUND error and exit 1.
export RETRY_DELAY=0
cat > "$WORK/gh" <<'FAKE'
#!/usr/bin/env bash
dir="$(dirname "$0")"
if [ -f "$dir/flaky" ]; then rm "$dir/flaky"; echo "HTTP 502" >&2; exit 1; fi
query="${4#query=}"
if [ -f "$dir/broken" ] && [[ "$query" == *"i$(cat "$dir/broken"):"* ]]; then echo "HTTP 502" >&2; exit 1; fi
if [[ "$query" == *closingIssuesReferences* ]]; then
  [ ! -f "$dir/down" ] || { echo "HTTP 502" >&2; exit 1; }
  nodes="$(awk '{printf "%s{\"number\":%s,\"repository\":{\"nameWithOwner\":\"%s\"}}", s, $1, $2; s=","}' "$dir/closing.txt")"
  json="{\"data\":{\"repository\":{\"pullRequest\":{\"closingIssuesReferences\":{\"nodes\":[$nodes]}}}}}"
else
  fields="" sep="" errors=""
  for n in $(grep -oE 'i[0-9]+:' <<< "$query" | tr -d 'i:'); do
    state="$(sed -nE "s/^$n (.*)/\1/p" "$dir/states.txt")"
    if [ -n "$state" ]; then
      fields+="$sep\"i$n\":{\"state\":\"${state^^}\"}"
    else
      fields+="$sep\"i$n\":null"
      errors=',"errors":[{"type":"NOT_FOUND"}]'
    fi
    sep=","
  done
  [ ! -f "$dir/down" ] || { echo "HTTP 502" >&2; exit 1; }
  json="{\"data\":{\"repository\":{$fields}}${errors-}}"
fi
echo "$json"
[ -z "${errors-}" ] || { echo "gh: Could not resolve to an issue or pull request" >&2; exit 1; }
FAKE
chmod +x "$WORK/gh"
: > "$WORK/closing.txt"
printf '%s\n' '1 open' '2 closed' '3 open' > "$WORK/states.txt"

page() {
  printf -- '---\ntitle: T\n%s\n---\n\n%s\n' "$1" "$2" > "$WORK/page.md"
}

link() { echo "[#$1](https://github.com/llm4s/llm4s/issues/$1)"; }

run() { GH="$WORK/gh" "$CHECK" "$WORK/page.md" > "$WORK/out" 2>&1; }

expect_pass() {
  if run; then PASSED=$((PASSED + 1)); else FAILED=$((FAILED + 1)); echo "FAIL: $1: expected success"; cat "$WORK/out"; fi
}

expect_fail() {
  local name="$1" message="$2"
  if run; then
    FAILED=$((FAILED + 1)); echo "FAIL: $name: expected failure"
  elif grep -qF -- "$message" "$WORK/out"; then
    PASSED=$((PASSED + 1))
  else
    FAILED=$((FAILED + 1)); echo "FAIL: $name: expected '$message' in:"; cat "$WORK/out"
  fi
}

page $'cites_open_issues: [1, 3]' "Open $(link 1) and $(link 3); done $(link 2)."
expect_pass "listed issues are open; another link needs no declaration"

page $'title2: x' "No issues here."
expect_pass "a page that cites no issue"

page $'cites_open_issues: [1, 2]' "$(link 1) $(link 2)"
expect_fail "an issue cited as open is closed" "cites #2 as open, but it is closed"

page $'cites_open_issues: [1, 3]' "$(link 1)"
expect_fail "a listed issue the page does not link" "lists #3 in its front matter but does not link it"

page $'cites_open_issues: [9]' "$(link 9)"
expect_fail "a listed number that does not exist is its page's error" "cites #9 as open, but it is unknown"

page $'cites_open_issues: [2]' "$(link 2) $(link 9)"
expect_fail "a missing number does not hide drift beside it" "cites #2 as open, but it is closed"
page $'title2: x' "$(link 1) $(link 9)"
if run && grep -qF "links open issue #1 without" "$WORK/out"; then PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: a missing number does not stop the audit"; cat "$WORK/out"; fi

touch "$WORK/down"
page $'cites_open_issues: [1]' "$(link 1)"
expect_fail "a failed call reads no state" "Could not read the issue states"
rm "$WORK/down"

# The advisory audit names an unlisted open issue, ignores a closed one, and never fails
page $'title2: x' "$(link 1) $(link 2)"
if run && grep -qF "links open issue #1 without" "$WORK/out" && ! grep -qF "#2" "$WORK/out"; then PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: audit of unlisted open links"; cat "$WORK/out"; fi
page $'title2: x' "$(link 9)"
expect_pass "a link the audit cannot read does not fail the check"

# --offline reads no state: a wrong state passes, a listed issue that is not linked fails
page $'cites_open_issues: [2, 9]' "$(link 2) $(link 9)"
if GH=/nonexistent "$CHECK" --offline "$WORK/page.md" > "$WORK/out" 2>&1; then PASSED=$((PASSED + 1)); else
  FAILED=$((FAILED + 1)); echo "FAIL: --offline reads no state"; cat "$WORK/out"; fi
page $'cites_open_issues: [3]' "$(link 1)"
if GH=/nonexistent "$CHECK" --offline "$WORK/page.md" > "$WORK/out" 2>&1; then
  FAILED=$((FAILED + 1)); echo "FAIL: --offline fails a listed issue that is not linked"
else PASSED=$((PASSED + 1)); fi

# With no page given, every page the site serves is checked (#2833): a page anywhere under docs/, a news post, not a
# `_` directory or a path _config.yml excludes. All states come from one query.
SITE="$WORK/site"
mkdir -p "$SITE/docs/guide" "$SITE/docs/rfcs" "$SITE/docs/_includes" "$SITE/docs/design" "$SITE/docs/_posts"
printf 'title: x\nexclude:\n  - design/\n  - notes.md\n' > "$SITE/docs/_config.yml"
printf -- '---\ntitle: G\ncites_open_issues: [1]\n---\n%s\n' "$(link 1)" > "$SITE/docs/guide/g.md"
printf -- '---\ntitle: G2\ncites_open_issues: [1]\n---\n%s\n' "$(link 1)" > "$SITE/docs/guide/g2.md"
printf -- '---\ntitle: Plain\n---\nNo issues.\n' > "$SITE/docs/guide/plain.md"
for f in _includes/inc.md design/d.md notes.md; do printf -- '---\ntitle: X\n---\n%s\n' "$(link 3)" > "$SITE/docs/$f"; done
cat > "$WORK/counting-gh" <<FAKE
#!/usr/bin/env bash
echo "\$2" >> "$WORK/calls"
exec "$WORK/gh" "\$@"
FAKE
chmod +x "$WORK/counting-gh"
: > "$WORK/calls"
if DOCS_ROOT="$SITE" GH="$WORK/counting-gh" "$CHECK" > "$WORK/out" 2>&1 && [ "$(wc -l < "$WORK/calls")" -eq 1 ]; then
  PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: default scope, excluded paths, one query for all issues"; cat "$WORK/out" "$WORK/calls"; fi
printf -- '---\ntitle: R\ncites_open_issues: [2]\n---\n%s\n' "$(link 2)" > "$SITE/docs/rfcs/r.md"
if DOCS_ROOT="$SITE" GH="$WORK/gh" "$CHECK" > "$WORK/out" 2>&1; then
  FAILED=$((FAILED + 1)); echo "FAIL: a stale claim on any served page fails"
elif grep -qF "docs/rfcs/r.md cites #2" "$WORK/out"; then PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: expected docs/rfcs/r.md in:"; cat "$WORK/out"; fi
rm "$SITE/docs/rfcs/r.md"
printf -- '---\ntitle: P\ncites_open_issues: [2]\n---\n%s\n' "$(link 2)" > "$SITE/docs/_posts/2026-01-01-p.md"
if DOCS_ROOT="$SITE" GH="$WORK/gh" "$CHECK" > "$WORK/out" 2>&1; then
  FAILED=$((FAILED + 1)); echo "FAIL: a news post is checked"
else PASSED=$((PASSED + 1)); fi

# Every page in this repository links the issues it lists (states are checked in CI, online)
if "$CHECK" --offline > "$WORK/out" 2>&1; then PASSED=$((PASSED + 1)); else
  FAILED=$((FAILED + 1)); echo "FAIL: the repository's own pages"; cat "$WORK/out"; fi

# --pr checks only the issues the pull request closes (#3714)
run_pr() { GH="$WORK/gh" "$CHECK" --pr 7 "$WORK/page.md" > "$WORK/out" 2>&1; }
expect_pr() { # name, expected exit code, expected output
  local code=0
  run_pr || code=$?
  if [ "$code" -eq "$2" ] && grep -qF -- "$3" "$WORK/out"; then PASSED=$((PASSED + 1))
  else FAILED=$((FAILED + 1)); echo "FAIL: $1: exit $code"; cat "$WORK/out"; fi
}
page $'cites_open_issues: [1]' "$(link 1)"
echo '1 llm4s/llm4s' > "$WORK/closing.txt"
expect_pr "a page still cites as open what the PR closes" 1 "cites #1 as open, but this pull request closes it"
echo '1 other/repo' > "$WORK/closing.txt"
expect_pr "another repository's issue of the same number" 0 "No page cites as open"
echo '3 llm4s/llm4s' > "$WORK/closing.txt"
page $'cites_open_issues: [2]' "$(link 2)"
expect_pr "an unrelated closed issue does not fail the PR" 0 "No page cites as open"
page $'title2: x' "$(link 3)"
expect_pr "a page updated before the merge passes" 0 "No page cites as open"
page $'cites_open_issues: [1]' "No link."
expect_pr "declarations are still checked" 1 "lists #1 in its front matter but does not link it"
touch "$WORK/down"
page $'cites_open_issues: [1]' "$(link 1)"
expect_pr "an API failure does not fail the PR" 0 "Could not check"
rm "$WORK/down"

# One failed call is retried
touch "$WORK/flaky"
expect_pr "a single API failure is retried" 0 "No page cites as open"

# A linked merged pull request counts as closed
echo '4 merged' >> "$WORK/states.txt"
page $'cites_open_issues: [4]' "$(link 4)"
expect_fail "a merged pull request is closed" "cites #4 as open, but it is closed"

# More than 100 issues take a second query
: > "$WORK/states.txt"; list=""; body=""
for n in $(seq 1 101); do echo "$n open" >> "$WORK/states.txt"; list+="$n,"; body+="$(link "$n") "; done
page "cites_open_issues: [${list%,}]" "$body"
: > "$WORK/calls"
if GH="$WORK/counting-gh" "$CHECK" "$WORK/page.md" > "$WORK/out" 2>&1 && [ "$(wc -l < "$WORK/calls")" -eq 2 ]; then
  PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: 101 issues in two queries"; cat "$WORK/out"; fi

# Drift report (#3714): one tracking issue, filed or updated when a cited issue is closed or reopened
cat > "$WORK/drift-gh" <<'FAKE'
#!/usr/bin/env bash
dir="$(dirname "$0")"
case "$1 $2" in
  "api graphql") exec "$dir/gh" "$@" ;;
  "api --paginate")
    [ "$3" = 'repos/llm4s/llm4s/issues?state=open&per_page=100' ] && [ "$4" = '--jq' ] || exit 1
    echo '[{"number":99,"title":"Docs pages cite issues whose state has changed","pull_request":{}},{"number":98,"title":"Docs pages cite issues whose state has changed (old)"}]' | jq -r "$5"
    if [ -n "$(cat "$dir/tracking")" ]; then
      printf '[{"number":%s,"title":"Docs pages cite issues whose state has changed"}]\n' "$(cat "$dir/tracking")" | jq -r "$5"
    fi
    ;;
  "api "*) echo "closed as not_planned by someone" ;;
  "issue view") cat "$dir/body" 2>/dev/null || true ;;
  "issue edit"|"issue create")
    echo "$*" >> "$dir/writes"
    for arg in "$@"; do
      if [ -f "$dir/persist" ] && [ "${previous:-}" = '--body' ]; then printf '%s\n' "$arg" > "$dir/body"; fi
      previous="$arg"
    done
    ;;
  *) echo "$*" >> "$dir/writes" ;;
esac
FAKE
chmod +x "$WORK/drift-gh"

expect_drift() { # name, tracking issue number or empty, text the writes must contain or empty for no writes
  echo "$2" > "$WORK/tracking"; : > "$WORK/writes"
  GH="$WORK/drift-gh" "$REPO_ROOT/scripts/report-cited-issues-drift.sh" "$WORK/page.md" > "$WORK/out" 2>&1 || true
  if { [ -z "$3" ] && [ ! -s "$WORK/writes" ]; } || { [ -n "$3" ] && grep -qF -- "$3" "$WORK/writes"; }; then
    PASSED=$((PASSED + 1))
  else FAILED=$((FAILED + 1)); echo "FAIL: $1"; cat "$WORK/out" "$WORK/writes"; fi
}
printf '%s\n' '1 open' '2 closed' > "$WORK/states.txt"
page $'cites_open_issues: [2]' "$(link 2)"
expect_drift "drift on close files an issue" "" "issue create"
expect_drift "drift on close says why it closed" "" "closed as not_planned"
expect_drift "further drift updates the same issue" 9 "issue edit 9"
# Reopened: the page no longer calls it not done, so the tracking issue closes and the audit mentions it
printf '%s\n' '1 open' '2 open' > "$WORK/states.txt"
expect_drift "drift on reopen closes the tracking issue" 9 "issue close 9"
printf '%s\n' '1 open' '2 closed' > "$WORK/states.txt"
page $'cites_open_issues: [2]' "$(link 1) $(link 2)"
expect_drift "the tracking issue carries the audit" "" "links open issue #1"
page $'cites_open_issues: [1]' "$(link 1)"
expect_drift "no drift closes the tracking issue" 9 "issue close 9"
expect_drift "no drift and no tracking issue writes nothing" "" ""
export REOPENED=1
page $'title2: x' "$(link 1)"
expect_drift "reopening an unlisted linked issue files an issue" "" "<!-- reopened: 1 -->"
export REOPENED=3
expect_drift "reopening an issue no page links writes nothing" "" ""
unset REOPENED
echo '<!-- reopened: 1 -->' > "$WORK/body"
expect_drift "a later run keeps the reopened issue" 9 "<!-- reopened: 1 -->"
page $'cites_open_issues: [1]' "$(link 1)"
expect_drift "listing it closes the tracking issue" 9 "issue close 9"
rm "$WORK/body"

# Separate reopen runs find the same tracking issue on a later REST page and retain both markers.
printf '%s\n' '1 open' '3 open' > "$WORK/states.txt"
page $'title2: x' "$(link 1) $(link 3)"
touch "$WORK/persist"
export REOPENED=1
expect_drift "first reopen creates tracking issue, ignoring PR and partial title" "" "issue create"
export REOPENED=3
expect_drift "second reopen edits the tracking issue from the later page" 9 "issue edit 9"
if grep -qF '<!-- reopened: 1 3 -->' "$WORK/body"; then PASSED=$((PASSED + 1))
else FAILED=$((FAILED + 1)); echo "FAIL: second reopen preserves both issue numbers"; cat "$WORK/body"; fi
unset REOPENED
expect_drift "a later run retains both recorded numbers" 9 "<!-- reopened: 1 3 -->"
rm "$WORK/body" "$WORK/persist"

# The audit of unlisted links fails while the check of listed ones works
echo 3 > "$WORK/broken"
page $'cites_open_issues: [2]' "$(link 2) $(link 3)"
printf '%s\n' '1 open' '2 closed' '3 open' > "$WORK/states.txt"
echo '<!-- reopened: 1 -->' > "$WORK/body"
expect_drift "a failed audit still reports drift" 9 "cites #2 as open"
expect_drift "a failed audit keeps the recorded issues" 9 "<!-- reopened: 1 -->"
rm "$WORK/body"
page $'title2: x' "$(link 3)"
export REOPENED=3
echo "" > "$WORK/tracking"; : > "$WORK/writes"
if GH="$WORK/drift-gh" "$REPO_ROOT/scripts/report-cited-issues-drift.sh" "$WORK/page.md" > "$WORK/out" 2>&1; then
  FAILED=$((FAILED + 1)); echo "FAIL: a reopened issue that cannot be audited fails the run"
else PASSED=$((PASSED + 1)); fi
unset REOPENED
rm "$WORK/broken"

page $'cites_open_issues: [1]' "$(link 1)"
touch "$WORK/down"
expect_drift "an API failure leaves the tracking issue alone" 9 ""
rm "$WORK/down"

echo "check-cited-issues tests: $PASSED passed, $FAILED failed"
[ "$FAILED" -eq 0 ]
