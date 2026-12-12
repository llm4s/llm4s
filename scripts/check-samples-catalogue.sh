#!/usr/bin/env bash
# Fails when docs/_data/samples.yml, the sample catalogue docs/examples/index.md renders (#3778), is not what the
# samples say now: a sample added, removed or renamed, its Scaladoc description or `@needs` line changed, or its
# imports moved to another module.
#
# The catalogue is generated (`sbt generateSamplesCatalogue`, project/SamplesCatalogue.scala). `sbt "dumpBuildModel
# FILE"` embeds the same text in the build model, or the reasons it cannot be written (a sample with no Scaladoc, a
# package folder with no category, an import that resolves to no published module, two samples with one anchor), so
# this check needs no sbt of its own.
#
# Usage: scripts/check-samples-catalogue.sh --model FILE [REPO_ROOT]
# Exit 0 = current. 1 = stale or cannot be generated. 2 = bad arguments or an unreadable model.
set -euo pipefail

MODEL=""
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
while [ $# -gt 0 ]; do
  case "$1" in
    --model) MODEL="${2:?--model needs a file}"; shift 2 ;;
    -h|--help) sed -n '2,/^set -euo/p' "${BASH_SOURCE[0]}" | sed '$d'; exit 0 ;;
    *) ROOT="$1"; shift ;;
  esac
done
[ -n "$MODEL" ] || { echo "usage: $0 --model FILE [REPO_ROOT]" >&2; exit 2; }
[ -f "$MODEL" ] || { echo "No such build model: $MODEL" >&2; exit 2; }

python3 -I - "$MODEL" "$ROOT/docs/_data/samples.yml" <<'PY'
import difflib, json, sys
model_file, committed_file = sys.argv[1], sys.argv[2]
try:
    with open(model_file, encoding="utf-8") as f:
        model = json.load(f)
except (OSError, ValueError) as e:
    print(f"{model_file}: not a build model: {e}", file=sys.stderr)
    sys.exit(2)
cat = model.get("samplesCatalogue")
if not isinstance(cat, dict):
    print(f"{model_file} has no samplesCatalogue: write it again with sbt \"dumpBuildModel FILE\"", file=sys.stderr)
    sys.exit(2)
if cat.get("errors"):
    print("The sample catalogue cannot be generated (project/SamplesCatalogue.scala):")
    for e in cat["errors"]:
        print(f"  {e}")
    sys.exit(1)
expected = cat.get("yaml", "")
try:
    with open(committed_file, encoding="utf-8") as f:
        committed = f.read()
except OSError:
    committed = ""
if committed != expected:
    sys.stdout.writelines(difflib.unified_diff(committed.splitlines(True), expected.splitlines(True),
                                               "docs/_data/samples.yml (committed)", "docs/_data/samples.yml (build)"))
    print("\ndocs/_data/samples.yml is stale: run `sbt generateSamplesCatalogue` and commit it.")
    sys.exit(1)
print(f"docs/_data/samples.yml is current ({expected.count('      - name:')} samples).")
PY
