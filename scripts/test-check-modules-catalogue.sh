#!/usr/bin/env bash
# Tests for scripts/check-modules-catalogue.sh, on fixture build models: a current catalogue passes, a stale or missing
# one fails naming the regeneration command, a model that reports why the catalogue cannot be generated fails with
# that reason, and a model without the catalogue is refused. No sbt.
#
# Usage: scripts/test-check-modules-catalogue.sh
set -uo pipefail

CHECK="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/check-modules-catalogue.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PASSED=0
FAILED=0
ok() { PASSED=$((PASSED + 1)); }
ko() { FAILED=$((FAILED + 1)); echo "FAIL: $*"; }

mkdir -p "$WORK/repo/docs/_data"
printf 'count: 1\nareas: []\n' > "$WORK/repo/docs/_data/modules.yml"
echo '{"modulesCatalogue":{"yaml":"count: 1\nareas: []\n"}}' > "$WORK/current.json"
echo '{"modulesCatalogue":{"yaml":"count: 2\nareas: []\n"}}' > "$WORK/stale.json"
echo '{"modulesCatalogue":{"errors":["llm4s-new is published but has no entry"]}}' > "$WORK/errors.json"
echo '{"format":"1"}' > "$WORK/old.json"

out="$("$CHECK" --model "$WORK/current.json" "$WORK/repo" 2>&1)" && ok || ko "a current catalogue must pass: $out"

out="$("$CHECK" --model "$WORK/stale.json" "$WORK/repo" 2>&1)" && rc=0 || rc=$?
[ "$rc" -eq 1 ] && ok || ko "a stale catalogue must fail with 1, got $rc"
grep -q 'sbt generateModulesCatalogue' <<< "$out" && ok || ko "the failure names the command: $out"
grep -q '^+count: 2' <<< "$out" && ok || ko "the failure shows the diff: $out"

out="$("$CHECK" --model "$WORK/errors.json" "$WORK/repo" 2>&1)" && rc=0 || rc=$?
{ [ "$rc" -eq 1 ] && grep -q 'llm4s-new is published' <<< "$out"; } && ok || ko "a generation error is reported: $rc $out"

"$CHECK" --model "$WORK/old.json" "$WORK/repo" > /dev/null 2>&1 && rc=0 || rc=$?
[ "$rc" -eq 2 ] && ok || ko "a model without the catalogue must fail with 2, got $rc"

rm "$WORK/repo/docs/_data/modules.yml"
"$CHECK" --model "$WORK/current.json" "$WORK/repo" > /dev/null 2>&1 && ko "a missing catalogue must fail" || ok

"$CHECK" "$WORK/repo" > /dev/null 2>&1 && ko "no --model must fail" || ok

echo "check-modules-catalogue tests: $PASSED passed, $FAILED failed"
[ "$FAILED" -eq 0 ]
