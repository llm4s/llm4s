#!/usr/bin/env bash
# Tests for scripts/add-scaladoc-to-search.py (#2291), on a fake Scaladoc search index, and for the shape of the
# committed query list, scripts/search-queries.tsv, which the site's search gate types (site/checks/search.ts).
set -uo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADD="$REPO_ROOT/scripts/add-scaladoc-to-search.py"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
fails=0
expect() { # name expected-exit actual-exit
  if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "FAIL: $1 (exit $3, wanted $2)"; fails=$((fails + 1)); fi
}

site() { # dir: a folder with the Scaladoc's search index
  mkdir -p "$1/scaladoc/scripts"
  cat > "$1/scaladoc/scripts/searchData.js" <<'EOF'
pages = [{"l":"index.html#","e":false,"i":"","n":"llm4s-docs","t":"llm4s-docs","d":"","k":"static","x":""},
{"l":"org/llm4s/llmconnect.html#","e":false,"i":"","n":"org.llm4s.llmconnect","t":"org.llm4s.llmconnect","d":"","k":"package","x":""},
{"l":"org/llm4s/llmconnect/LLMClient.html#","e":false,"i":"","n":"LLMClient","t":"LLMClient","d":"org.llm4s.llmconnect","k":"trait","x":""},
{"l":"org/llm4s/llmconnect/LLMClient$.html#","e":false,"i":"","n":"LLMClient","t":"LLMClient","d":"org.llm4s.llmconnect","k":"object","x":""},
{"l":"org/llm4s/llmconnect/LLMClient.html#complete-0","e":false,"i":"","n":"complete","t":"complete","d":"org.llm4s.llmconnect.LLMClient","k":"def","x":""},
{"l":"org/llm4s/config/Llm4sConfig$.html#","e":false,"i":"","n":"Llm4sConfig","t":"Llm4sConfig","d":"org.llm4s.config","k":"object","x":""},
{"l":"org/llm4s/types.html#Result-0","e":false,"i":"","n":"Result","t":"Result","d":"org.llm4s.types","k":"type","x":""}];
EOF
}

site "$WORK/r"
recs="$(python3 "$ADD" --records "$WORK/r/scaladoc")"; expect "--records prints the types" 0 $?
[ "$(printf '%s' "$recs" | python3 -c 'import json,sys; print(" ".join(r["relUrl"] for r in json.load(sys.stdin)))')" = \
  "/scaladoc/org/llm4s/llmconnect/LLMClient.html /scaladoc/org/llm4s/config/Llm4sConfig\$.html /scaladoc/org/llm4s/types.html#Result-0" ]
expect "types only, not packages, members or a companion object" 0 $?
python3 "$ADD" --records "$WORK/r/nowhere" >/dev/null 2>&1; expect "--records without a Scaladoc fails" 1 $?
site "$WORK/c"; printf 'var x = 1;' > "$WORK/c/scaladoc/scripts/searchData.js"
python3 "$ADD" --records "$WORK/c/scaladoc" >/dev/null 2>&1; expect "an unreadable Scaladoc index fails" 1 $?
python3 "$ADD" "$WORK/r" >/dev/null 2>&1; expect "no --records is a usage error" 1 $?

# The committed list: twenty queries, each a query, a tab and a site path.
n="$(grep -vcE '^(#|$)' "$REPO_ROOT/scripts/search-queries.tsv")"
[ "$n" = 20 ]; expect "search-queries.tsv lists 20 queries ($n)" 0 $?
! grep -vE '^(#|$)' "$REPO_ROOT/scripts/search-queries.tsv" | grep -vqE $'^[^\t]+\t/[^\t ]*$'; expect "every query line is <query><TAB>/path" 0 $?

[ "$fails" = 0 ] || { echo "$fails failed"; exit 1; }
