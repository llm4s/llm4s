#!/usr/bin/env bash
# Builds llms.txt, llms-full.txt and llm4s-rules.md from the docs as pages.yml does, and fails when the build fails, a
# file is missing, llms.txt links a page that does not exist, or a Scala block of a page outside `DocSnippets.pages`
# lacks its "(not compile-checked)" marker (#2287). Also proves the check can fail: it removes a marker and a file
# from a copy and expects each to be reported. Also checks that the Modules page is in llms-full.txt with a rendered
# row per module of docs/_data/modules.yml, unreleased ones marked (#3773). Needs python3 only.
set -euo pipefail

cd "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GEN=scripts/generate-llms-txt.py
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

VERSION=$(sed -n 's/^latest_release: "\(.*\)"/\1/p' docs/_data/project.yml)
python3 "$GEN" --version "$VERSION" --out "$OUT"
python3 "$GEN" --check "$OUT"
for f in llm4s-rules.md; do test -s "$OUT/$f" || { echo "error: $f was not built (docs/ai-assistants.md lost its rules markers?)"; exit 1; }; done

# The rules block is what the page says to copy: it must still hold the ten rules.
n=$(grep -cE '^### [0-9]+\. ' "$OUT/llm4s-rules.md" || true)
[ "$n" -eq 10 ] || { echo "error: llm4s-rules.md has $n numbered rules, expected 10"; exit 1; }

# The module catalogue (#3773): docs/reference/modules.md, its tables rendered from docs/_data/modules.yml, with a row
# for every module the catalogue lists, and a module newer than the release marked as not released yet.
grep -q '^<!-- llms-page: reference/modules.md |' "$OUT/llms-full.txt" ||
  { echo "error: llms-full.txt has no reference/modules.md page"; exit 1; }
modules_page="$(awk '/^<!-- llms-page: reference\/modules.md /{on=1; next} /^<!-- llms-page: /{on=0} on' "$OUT/llms-full.txt")"
grep -q '{%' <<< "$modules_page" && { echo "error: the Modules page in llms-full.txt has unrendered Liquid"; exit 1; }
for a in $(sed -n 's/^      - artifact: "\(.*\)"$/\1/p' docs/_data/modules.yml); do
  grep -q "^| \`$a\`" <<< "$modules_page" || { echo "error: llms-full.txt's Modules page has no row for $a"; exit 1; }
done
unreleased=$(python3 -I - "$VERSION" docs/_data/modules.yml <<'PY'
import re, sys
key = lambda v: tuple(int(x) for x in v.split(".")[:3])
art = None
for line in open(sys.argv[2], encoding="utf-8"):
    m = re.match(r'^      - artifact: "(.*)"$', line)
    art = m.group(1) if m else art
    m = re.match(r'^        since: "(.*)"$', line)
    if m and key(m.group(1)) > key(sys.argv[1]):
        print(art)
PY
)
for a in $unreleased; do
  grep "^| \`$a\`" <<< "$modules_page" | grep -q 'Not yet released' ||
    { echo "error: llms-full.txt does not mark $a (newer than $VERSION) as not released"; exit 1; }
done
grep '^| `llm4s-core`' <<< "$modules_page" | grep -q 'Not yet released' &&
  { echo "error: llms-full.txt marks llm4s-core as not released"; exit 1; }

# Negative tests: the check must fail on a missing marker and on a missing file.
BAD="$(mktemp -d)"
trap 'rm -rf "$OUT" "$BAD"' EXIT
cp "$OUT"/* "$BAD"/
grep -v '^(not compile-checked)$' "$OUT/llms-full.txt" > "$BAD/llms-full.txt"
if python3 "$GEN" --check "$BAD" 2>/dev/null; then echo "error: the check accepted a llms-full.txt without its markers"; exit 1; fi
rm "$BAD/llms.txt"
if python3 "$GEN" --check "$BAD" 2>/dev/null; then echo "error: the check accepted a missing llms.txt"; exit 1; fi
echo "llms.txt, llms-full.txt and llm4s-rules.md build and check cleanly ($VERSION)."
