#!/usr/bin/env bash
# The key, restore keys and paths of the sbt dependency cache. Its one caller is .github/actions/restore-sbt-deps,
# which every CI job and .github/workflows/dependency-cache.yml (the cache's only writer) restore through, so the key
# a job looks for and the key the writer saves under are computed by the same code.
#
# Usage: scripts/sbt-deps-cache-key.sh ci|save     (run from the repository root; writes to $GITHUB_OUTPUT, or stdout)
#
# Key: sbt-deps-v2-<OS>-<YYYY-MM>-<hash> (v2: sbt 2, #3191, resolves everything through Coursier, plugins and the
# Scala 3 meta-build included, and never reads ~/.ivy2/cache, so sbt 1's entries are not restored). The hash covers what decides which artifacts get downloaded:
#   - the build files (tracked *.sbt, project/build.properties, project/**/*.scala and *.sbt), except the portable
#     spike's own build, which resolveAll never loads;
#   - .scalafmt.conf (the scalafmt version the checks fetch);
#   - the -Dllm4s.*Version overrides the Spring jobs in ci.yml pass, not the rest of ci.yml, which changes too often;
#   - this script, the restore action and dependency-cache.yml, so a change to how the cache is built rebuilds it.
# The month: the writer restores only this month's entries, so its first run each month starts empty and drops what
# the build no longer uses. Each save is otherwise the union of everything ever restored, and grows without limit.
#
# Restore keys:
#   save: only this month's prefix.
#   ci:   this month's, then any month's (early in a month).
set -euo pipefail

mode="${1:-}"
case "$mode" in ci|save) ;; *) echo "usage: $0 ci|save" >&2; exit 2;; esac

os="${RUNNER_OS:-$(uname -s)}"
month="$(date -u +%Y-%m)"

# Native paths: backslashes on Windows.
if [ "$os" = "Windows" ]; then
  home="${USERPROFILE:?USERPROFILE is not set}"
  s="\\"
  coursier="${home}${s}AppData${s}Local${s}Coursier${s}Cache"
elif [ "$os" = "macOS" ]; then
  home="$HOME"; s='/'; coursier="$home/Library/Caches/Coursier"
else
  home="$HOME"; s='/'; coursier="$home/.cache/coursier"
fi

hash="$(
  {
    # Without :(glob) magic a pathspec's * also matches /, so '*project/*.scala' is every .scala under any project/.
    git ls-files -z -- '*.sbt' '*project/build.properties' '*project/*.scala' \
      ':(exclude)docs/design/portable-spike/**' \
      .scalafmt.conf scripts/sbt-deps-cache-key.sh .github/actions/restore-sbt-deps \
      .github/workflows/dependency-cache.yml |
      sort -zu |
      while IFS= read -r -d '' f; do printf '== %s\n' "$f"; tr -d '\r' < "$f"; done
    printf '== spring\n'
    grep -oE -- '-Dllm4s\.[A-Za-z0-9]+=[^ ]+' .github/workflows/ci.yml | sort -u
  } | sha256sum | cut -c1-64
)"

prefix="sbt-deps-v2-${os}"
key="${prefix}-${month}-${hash}"
if [ "$mode" = "save" ]; then
  restore_keys="${prefix}-${month}-"
else
  restore_keys="${prefix}-${month}-
${prefix}-"
fi

out="${GITHUB_OUTPUT:-/dev/stdout}"
{
  echo "key=$key"
  echo 'restore-keys<<EOF'
  echo "$restore_keys"
  echo 'EOF'
  echo 'paths<<EOF'
  echo "${home}${s}.sbt"
  echo "$coursier"
  echo "!${home}${s}.sbt${s}*.lock"
  echo "!${home}${s}**${s}ivydata-*.properties"
  echo 'EOF'
} >> "$out"
