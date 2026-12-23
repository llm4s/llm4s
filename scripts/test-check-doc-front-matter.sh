#!/usr/bin/env bash
# Tests for scripts/check-doc-front-matter.sh (#3779): a good tree passes; a page with no type or an unknown one, an
# unknown module, a published module no page names, a page of only unreleased modules with no since, a malformed or
# too-new since and a fractional nav_order fail; both ratchets fail a page or group past the limit that is not listed,
# and a listed one that grew or went away; a listed group that shrank, and a `*` collection of any size, pass. Each case builds a small fixture tree; no sbt, no network.
#
# Usage: scripts/test-check-doc-front-matter.sh [CHECK_SCRIPT]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECK="${1:-$REPO_ROOT/scripts/check-doc-front-matter.sh}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

FAILURES=0
CASE=0
OUT=""
RC=0

# page PATH [FRONT_MATTER_LINE...]: a page with a title and the lines given.
page() {
  local f="$C/docs/$1"
  shift
  mkdir -p "$(dirname "$f")"
  { echo "---"; echo "title: T"; for l in "$@"; do echo "$l"; done; echo "---"; echo; echo "body"; } > "$f"
}

# map ROWS_JSON: site/ia/page-map.json
map() { printf '%s\n' "$1" > "$C/site/ia/page-map.json"; }

# A fixture with two modules, one unreleased, each named by a page, and a page map of two small groups.
new_case() {
  CASE=$((CASE + 1))
  C="$WORK/case$CASE"
  mkdir -p "$C/docs/_data" "$C/scripts" "$C/site/ia"
  printf 'exclude:\n  - design/\n' > "$C/docs/_config.yml"
  printf 'version: "1.0.0"\nlatest_release: "1.0.0"\n' > "$C/docs/_data/project.yml"
  cat > "$C/docs/_data/modules.yml" <<'EOF'
count: 2
areas:
  - name: "Core"
    modules:
      - artifact: "llm4s-core"
        since: "0.4.0"
        released: true
        guide: "/guide/core"
      - artifact: "llm4s-eval"
        since: "1.1.0"
        released: false
        guide: "/guide/evaluation"
EOF
  page guide/core.md "type: guide" "module: llm4s-core" "nav_order: 2"
  page guide/evaluation.md "type: guide" "module: [llm4s-eval]" "since: 1.1.0"
  page reference/index.md "type: reference"
  mkdir -p "$C/docs/design"; printf -- '---\ntitle: x\n---\n' > "$C/docs/design/record.md"   # excluded: no type needed
  map '[["Guides","Calling models","guide/core.md","keep",""],["Guides","Calling models","guide/evaluation.md","keep",""],["Reference","","reference/index.md","keep",""]]'
  echo "# header" > "$C/scripts/doc-long-pages.txt"
  echo "# header" > "$C/scripts/doc-nav-groups.txt"
}

run() { OUT=$(DOC_FM_ROOT="$C" "$CHECK" 2>&1) && RC=0 || RC=$?; }
fail() { echo "FAIL case $CASE ($1)"; echo "$OUT" | sed 's/^/    /'; FAILURES=$((FAILURES + 1)); }
expect_pass() { run; [ "$RC" -eq 0 ] || fail "$1: expected a pass, got exit $RC"; }
expect_fail() { # NAME PATTERN
  run
  if [ "$RC" -eq 0 ]; then fail "$1: expected a failure, got a pass"
  elif ! echo "$OUT" | grep -qE "$2"; then fail "$1: output does not match /$2/"; fi
}

# 13 pages for a group past the limit: GROUP_ROWS holds their page-map rows.
many_pages() { # COUNT
  GROUP_ROWS=""
  for i in $(seq 1 "$1"); do
    page "guide/agents/p$i.md" "type: guide"
    GROUP_ROWS="$GROUP_ROWS,[\"Guides\",\"Agents\",\"guide/agents/p$i.md\",\"keep\",\"\"]"
  done
}

new_case; expect_pass "a good tree"
new_case; page reference/index.md; expect_fail "a page with no type" "reference/index.md: no \`type:\`"
new_case; page reference/index.md "type: howto"; expect_fail "an unknown type" "type \`howto\` is not one of"
new_case; page _posts/2026-01-01-x.md; expect_fail "a news post is a page too" "_posts/2026-01-01-x.md: no \`type:\`"
new_case; page reference/index.md "type: reference" "module: llm4s-nope"; expect_fail "an unknown module" "module \`llm4s-nope\` is not a published artifact"
new_case; page guide/core.md "type: guide"; expect_fail "a module no page names" "published module llm4s-core is no page"
new_case; page guide/core.md "type: guide" "module:" "  - llm4s-core" "  - llm4s-core"; expect_fail "a module named twice, as a block list" "names an artifact twice"
new_case; page guide/core.md "type: guide" "module:" "  - llm4s-core"; expect_pass "a block list of modules"
new_case; page guide/evaluation.md "type: guide" "module: llm4s-eval"; expect_fail "only unreleased modules and no since" "declare the \`since:\` release"
new_case; page guide/evaluation.md "type: guide" "module: llm4s-eval" "since: 1.1"; expect_fail "a since that is not X.Y.Z" "since \`1.1\` is not a release"
new_case; page guide/evaluation.md "type: guide" "module: llm4s-eval" "since: 1.2.0"; expect_fail "a since past the next release" "past the next release after 1.0.0"
new_case; page guide/evaluation.md "type: guide" "module: llm4s-eval" "since: 2.0.0"; expect_pass "the next major is a next release"
new_case; page reference/index.md "type: reference" "since: 0.5.0"; expect_pass "an old since is allowed"
new_case; page guide/core.md "type: guide" "module: llm4s-core" "nav_order: 1.5"; expect_fail "a fractional nav_order" "nav_order \`1.5\` is not an integer"

# long pages
new_case; seq 1 801 >> "$C/docs/reference/index.md"; expect_fail "a long page not on the list" "reference/index.md: [0-9]+ lines, over 800"
new_case; seq 1 801 >> "$C/docs/reference/index.md"; echo "reference/index.md" >> "$C/scripts/doc-long-pages.txt"; expect_pass "a listed long page"
new_case; echo "reference/index.md" >> "$C/scripts/doc-long-pages.txt"; expect_fail "a listed page now short" "reference/index.md is [0-9]+ lines now, within 800; delete its line"
new_case; echo "guide/gone.md" >> "$C/scripts/doc-long-pages.txt"; expect_fail "a listed page that is gone" "guide/gone.md is not a page"

# navigation groups
new_case; many_pages 13; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS]"
page guide/core.md "type: guide" "module: llm4s-core"
expect_fail "a group of 13 not on the list" "group 'Guides > Agents' has 13 pages, over 12"
new_case; many_pages 13; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS]"
echo "Guides | Agents | 13" >> "$C/scripts/doc-nav-groups.txt"; expect_pass "a listed group at its count"
new_case; many_pages 14; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS]"
echo "Guides | Agents | 13" >> "$C/scripts/doc-nav-groups.txt"; expect_fail "a listed group that grew" "has 14 pages, over its 13"
new_case; many_pages 14; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS]"
echo "Guides | Agents | 15" >> "$C/scripts/doc-nav-groups.txt"; expect_pass "a listed group that shrank needs no edit"
new_case; many_pages 14; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS]"
echo "Guides | Agents | *" >> "$C/scripts/doc-nav-groups.txt"; expect_pass "a collection group has no ceiling"
new_case; echo "Guides | Calling models | 13" >> "$C/scripts/doc-nav-groups.txt"; expect_fail "a listed group within the limit" "'Guides > Calling models' has 2 pages now, within 12; delete its line"
new_case; many_pages 13; map "[[\"Reference\",\"\",\"reference/index.md\",\"keep\",\"\"]$GROUP_ROWS,[\"Guides\",\"Agents\",\"new: guide/agents/later.md\",\"new\",\"\"]]"
sed -i.bak 's/"guide\/agents\/p1.md","keep"/"guide\/agents\/p1.md","off"/' "$C/site/ia/page-map.json"
expect_pass "pages off the sidebar and pages still to write are not counted"
new_case; echo "Guides | Agents" >> "$C/scripts/doc-nav-groups.txt"; expect_fail "a malformed group line" "is not \`section \| group \| ceiling\`"

if [ "$FAILURES" -gt 0 ]; then
  echo "check-doc-front-matter tests: $FAILURES of $CASE case(s) failed" >&2
  exit 1
fi
echo "check-doc-front-matter tests: all $CASE cases passed"
