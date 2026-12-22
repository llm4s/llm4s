#!/usr/bin/env bash
# Fails when a docs page links an llm4s issue without saying how it cites it, or cites an issue as open and the issue is
# closed, or as done and it is open (#2290, #2833).
#
# docs/guide/comparison.md described six closed issues as missing features for weeks, and guide/java.md, spring-boot.md
# and quarkus.md cited four closed issues as open, because nothing noticed when they closed. Every page that links an
# issue of llm4s/llm4s (https://github.com/llm4s/llm4s/issues/N) declares, in its front matter, how it cites each one:
#
#   cites_open_issues: [1442]          # "is an open issue", "tracked in", "not yet": each must still be open
#   cites_closed_issues: [1475, 1493]  # "added in", "fixed by": each must be closed
#   cites_issues: [2341]               # a pointer whose state the text does not depend on ("see #2341"): any state
#   cites_issues: all                  # every link is such a pointer: a release post, a migration guide, an RFC
#
# and this check fails when
#   - a page links an issue that no list names, so a new citation cannot skip the check;
#   - a listed issue is not linked on the page (a stale list), or is in two lists;
#   - a cites_open_issues issue is closed, or a cites_closed_issues issue is open: the page needs refreshing.
#
# The declaration is required rather than inferred because a link alone does not say what the text claims about the
# issue: only the author knows whether "(#1472)" means "tracked in" or "added in".
#
# Pages checked: by default every page the site serves (docs/**/*.md, except under a `_` directory other than _posts
# and the paths `exclude:` in docs/_config.yml names, as scripts/check-doc-seo.sh reads them); or the pages given.
#
# `--pr N` checks only the issues pull request N closes (#3714): it fails when a page still cites one of them as open, so
# the pull request that closes an issue updates the pages. No other issue's state can fail it, and if GitHub cannot be
# read it says "Could not check" and passes.
#
# The states come from the GitHub GraphQL API through `gh api` (GH_TOKEN must be set in CI), up to 100 issues per query,
# and a failed call is retried once. CI runs
# `--pr` on pull requests, and the all-pages check (scripts/report-cited-issues-drift.sh) weekly and when an issue is
# closed or reopened (.github/workflows/docs-cited-issues.yml). `--offline` checks only the declarations, with no
# network: Quick Checks and scripts/check-docs.sh run it so. scripts/test-check-cited-issues.sh runs it against a fake
# `gh`.
#
# Usage: scripts/check-cited-issues.sh [--offline | --pr <number>] [page.md ...]
#   GH        the gh executable (default: gh)
#   REPO      the repository the issues belong to (default: llm4s/llm4s)
#   RETRY_DELAY seconds to wait before retrying a failed call (default: 5)
#   DOCS_ROOT the repository root whose docs/ are checked by default (default: this script's)
set -euo pipefail

REPO_ROOT="${DOCS_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GH="${GH:-gh}"
REPO="${REPO:-llm4s/llm4s}"
OFFLINE=false
PR=""
if [ "${1:-}" = "--offline" ]; then
  OFFLINE=true
  shift
elif [ "${1:-}" = "--pr" ]; then
  PR="${2:-}"
  [[ "$PR" =~ ^[0-9]+$ ]] || { echo "--pr needs a pull request number" >&2; exit 2; }
  shift 2
fi

pages=()
if [ $# -gt 0 ]; then
  pages=("$@")
else
  while IFS= read -r p; do pages+=("$p"); done < <(
    cd "$REPO_ROOT" && python3 - <<'PYEOF'
import pathlib, re
cfg = pathlib.Path("docs/_config.yml")
excludes = []
if cfg.exists():
    m = re.search(r"^exclude:[ \t]*\n((?:[ \t]*(?:-.*|#.*)?\n)+)", cfg.read_text(encoding="utf-8"), re.M)
    if m:
        excludes = [re.sub(r"\s+#.*$", "", l.strip()[1:]).strip().strip("\"'")
                    for l in m.group(1).splitlines() if l.strip().startswith("-")]
root = pathlib.Path("docs")
for p in sorted(root.rglob("*.md")):
    rel = p.relative_to(root).as_posix()
    parts = rel.split("/")
    if any(x.startswith(("_", ".")) and x != "_posts" for x in parts[:-1]):
        continue
    if any(ex.endswith("/") and (rel + "/").startswith(ex) or rel == ex.rstrip("/") for ex in excludes):
        continue
    print(p.resolve())
PYEOF
  )
  [ "${#pages[@]}" -gt 0 ] || { echo "No docs pages found under $REPO_ROOT/docs" >&2; exit 2; }
fi

# The value of a front-matter key, on one line.
front_matter_value() {
  local key="$1" file="$2"
  awk 'NR == 1 && $0 == "---" { inside = 1; next } inside && $0 == "---" { exit } inside { print }' "$file" |
    sed -nE "s/^${key}:[[:space:]]*(.*)$/\1/p" | head -1
}

# The numbers of a front-matter list `key: [1, 2]`, one per line.
front_matter_list() {
  front_matter_value "$1" "$2" | sed -nE 's/^\[([^]]*)\].*/\1/p' | tr ',' '\n' | tr -d ' ' | grep -E '^[0-9]+$' || true
}

errors=0
fail() { echo "ERROR: $*" >&2; errors=$((errors + 1)); }

# Runs a GraphQL query on $REPO and prints what the jq filter $2 selects, retrying once.
graphql() {
  local query="query { repository(owner: \"${REPO%/*}\", name: \"${REPO#*/}\") { $1 } }" out
  if ! out="$("$GH" api graphql -f query="$query" --jq "$2")"; then
    sleep "${RETRY_DELAY:-5}"
    out="$("$GH" api graphql -f query="$query" --jq "$2")" || return 1
  fi
  printf '%s\n' "$out"
}

# Prints "<number> <state>" for each issue number given, 100 to a query. A merged pull request counts as closed.
read_states() {
  local fields n
  while [ $# -gt 0 ]; do
    fields=""
    for n in "${@:1:100}"; do
      fields+=" i$n: issueOrPullRequest(number: $n) { ... on Issue { state } ... on PullRequest { state } }"
    done
    shift "$(($# < 100 ? $# : 100))"
    graphql "$fields" '.data.repository | to_entries[] | "\(.key[1:]) \(.value.state | ascii_downcase | sub("merged"; "closed"))"' ||
      return 1
  done
}

open_claims=()   # "<issue> <page>"
closed_claims=() # "<issue> <page>"

checked=0
for page in "${pages[@]}"; do
  [ -f "$page" ] || { echo "No such file: $page" >&2; exit 2; }
  name="${page#"$REPO_ROOT"/}"
  linked="$(grep -oE "https://github\.com/${REPO}/issues/[0-9]+" "$page" | sed -E 's#.*/##' | sort -un || true)"
  open_list="$(front_matter_list cites_open_issues "$page" | sort -un)"
  closed_list="$(front_matter_list cites_closed_issues "$page" | sort -un)"
  any_value="$(front_matter_value cites_issues "$page")"
  any_list="$(front_matter_list cites_issues "$page" | sort -un)"
  all=false
  [ "$any_value" = "all" ] && all=true
  [ -n "$linked$open_list$closed_list$any_list" ] || [ "$all" = true ] || continue
  checked=$((checked + 1))

  if [ "$all" = true ]; then
    [ -z "$open_list$closed_list" ] ||
      fail "$name declares cites_issues: all, so it cannot also list issues as open or closed"
    [ -n "$linked" ] || fail "$name declares cites_issues: all but links no issue: remove it"
    continue
  fi
  for n in $linked; do
    if ! grep -qx "$n" <<< "$open_list" && ! grep -qx "$n" <<< "$closed_list" && ! grep -qx "$n" <<< "$any_list"; then
      fail "$name links #$n, which neither cites_open_issues, cites_closed_issues nor cites_issues lists"
    fi
  done
  for n in $open_list $closed_list $any_list; do
    grep -qx "$n" <<< "$linked" || fail "$name lists #$n in its front matter but does not link it"
  done
  for n in $(printf '%s\n' $open_list $closed_list $any_list | sort -n | uniq -d); do
    fail "$name lists #$n in more than one of cites_open_issues, cites_closed_issues and cites_issues"
  done

  for n in $open_list; do open_claims+=("$n $name"); done
  for n in $closed_list; do closed_claims+=("$n $name"); done
done

if [ -n "$PR" ]; then
  filter=".data.repository.pullRequest.closingIssuesReferences.nodes[] | select(.repository.nameWithOwner == \"$REPO\") | .number"
  if closing="$(graphql "pullRequest(number: $PR) { closingIssuesReferences(first: 100) { nodes { number repository { nameWithOwner } } } }" "$filter")"; then
    for claim in ${open_claims[@]+"${open_claims[@]}"}; do
      n="${claim%% *}"
      ! grep -qx "$n" <<< "$closing" ||
        fail "${claim#* } cites #$n as open, but this pull request closes it: update the page and move it to cites_closed_issues"
    done
  else
    echo "Could not check: the issues pull request #$PR closes could not be read from GitHub." >&2
    PR_UNREAD=true
  fi
elif [ "$OFFLINE" = false ]; then
  wanted="$(printf '%s\n' ${open_claims[@]+"${open_claims[@]}"} ${closed_claims[@]+"${closed_claims[@]}"} | awk 'NF {print $1}' | sort -un)"
  states="$(read_states $wanted)" || { echo "Could not read the issue states from GitHub" >&2; exit 2; }
  for claim in ${open_claims[@]+"${open_claims[@]}"}; do
    n="${claim%% *}"
    state="$(sed -nE "s/^$n (.*)/\1/p" <<< "$states")"
    [ "$state" = "open" ] || fail "${claim#* } cites #$n as open, but it is ${state:-unknown}: update the page and move it to cites_closed_issues"
  done
  for claim in ${closed_claims[@]+"${closed_claims[@]}"}; do
    n="${claim%% *}"
    state="$(sed -nE "s/^$n (.*)/\1/p" <<< "$states")"
    [ "$state" = "closed" ] || fail "${claim#* } cites #$n as closed, but it is ${state:-unknown}"
  done
fi

if [ "$errors" -gt 0 ]; then
  echo "$errors problem(s) with cited issues." >&2
  exit 1
fi
if [ -n "$PR" ]; then
  [ "${PR_UNREAD:-false}" = true ] ||
    echo "No page cites as open an issue pull request #$PR closes ($checked page(s) cite issues)."
elif [ "$OFFLINE" = true ]; then
  echo "Every linked issue is declared ($checked page(s) cite issues; states not checked: --offline)."
else
  echo "Cited issues are in the state their pages say ($checked page(s) cite issues)."
fi
