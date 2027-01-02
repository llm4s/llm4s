#!/usr/bin/env bash
# Tests for scripts/check-sbt-invocations.sh: fixture files, no sbt, no network.
set -uo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHECK="$REPO_ROOT/scripts/check-sbt-invocations.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PASSED=0; FAILED=0
ok() { echo "ok   [$1]"; PASSED=$((PASSED + 1)); }
bad() { echo "FAIL [$1]: $2"; FAILED=$((FAILED + 1)); }
# expect <label> <0|1> <file name> <content>
expect() {
  local f="$WORK/$3"
  printf '%s\n' "$4" > "$f"
  "$CHECK" "$f" > "$WORK/out" 2>&1; local rc=$?
  if [ "$rc" = "$2" ]; then ok "$1"; else bad "$1" "exit $rc, expected $2: $(cat "$WORK/out")"; fi
}

expect "a script with one command"                    0 a.sh 'sbt compile'
expect "a script with one quoted multi-command"       0 b.sh 'sbt "clean; compile; test"'
expect "a script with options and one command"        0 c.sh 'sbt -batch -Dx=y "core/test"'
expect "a script with separate commands"              1 d.sh 'sbt clean compile'
expect "a script after &&"                            1 e.sh 'cd x && sbt a b'
expect "the retry wrapper with separate commands"     1 f.sh 'scripts/retry-on-transient-network.sh sbt coverage test'
expect "an array of commands"                         1 g.sh 'sbt "${CMDS[@]}"'
expect "--server allows separate commands"            0 h.sh 'sbt --server a b'
expect "a comment is not a call"                      0 i.sh '# run sbt clean compile first'
expect "echoed text is not a call"                    0 j.sh 'echo "with sbt (pass --model FILE)"'
expect "a pipe ends the call"                         0 k.sh 'sbt -error listPublishedArtifacts 2>/dev/null | grep x'
expect "markdown inline code with separate commands"  1 l.md 'Run `sbt coverage core/test core/coverageReport`.'
expect "markdown inline code, joined"                 0 m.md 'Run `sbt "coverage; core/test"`.'
expect "a fenced shell line"                          1 n.md $'```bash\nsbt clean test\n```'
expect "prose about sbt is not a call"                0 o.md 'sbt never compiles these files.'
expect "sbt new is a launcher command"                0 p.md '`sbt new llm4s/llm4s.g8 --name=x`'
expect "an allowed line"                              0 q.md 'so `sbt clean test` fails <!-- sbt-invocations: allow -->'
expect "a build.sbt comment"                          1 r.sbt '// Measured (`sbt coverage x/test x/coverageReport`)'
expect "build.sbt code is not read"                   0 s.sbt 'val x = "sbt a b"'
expect "a dev container command"                      1 t.json '"updateContentCommand": "sbt -batch a/compile b/compile",'
expect "a dev container command, joined"              0 u.json '"updateContentCommand": "sbt -batch \"a/compile; b/compile\"",'

# The repository itself passes.
if "$CHECK" > "$WORK/repo" 2>&1; then ok "the repository passes"; else bad "the repository passes" "$(cat "$WORK/repo")"; fi

echo
echo "$PASSED passed, $FAILED failed"
[ "$FAILED" -eq 0 ]
