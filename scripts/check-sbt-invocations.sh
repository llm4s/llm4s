#!/usr/bin/env bash
# Fails when the repository runs, or tells a reader to run, sbt with several commands as separate arguments
# (`sbt clean compile test`). sbt 2's launcher runs its native client, which joins its arguments into one command
# line, so such a call fails on a contributor's machine with "Expected whitespace character" (#3191). Write the
# commands as one argument, `sbt "clean; compile; test"`, or name an alias. CI's own steps (.github/) are not checked:
# CI runs sbt in server mode on Linux and macOS (.github/actions/setup-build), where separate arguments run one after
# another, and its Windows steps pass one command.
#
# What is read, and where in it an sbt call is looked for:
#   - shell scripts (scripts/*.sh, hooks/*, .devcontainer/*.sh): code in command position (a line's start, after `;`, `&&`, `||`, `|`,
#     `(`, `$(`, `then`, `do`, `else`, or the retry wrapper), not comments or echoed text;
#   - the dev container (.devcontainer/*.json): "sbt ..." strings;
#   - Markdown (outside docs/blog, docs/_posts, docs/design, docs/rfcs, docs/superpowers): `inline code`, and the
#     shell lines of fenced blocks;
#   - build.sbt and project/*.scala: `inline code` in comments.
# Options (`-batch`, `-Dx=y`, `-J...`) are not commands; `sbt --server a b` (one JVM, separate commands) and `sbt new
# <template>` are allowed, and so is a line that says `sbt-invocations: allow`.
#
# Usage: scripts/check-sbt-invocations.sh [FILE...]   (default: the repository's files, run from anywhere)
# Exit status: 0 when none is found, 1 when one is (each listed as file:line), 2 on a usage error.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [ $# -gt 0 ]; then
  files=("$@")
else
  files=()
  while IFS= read -r -d '' f; do files+=("$f"); done < <(
    git ls-files -z -- 'scripts/*.sh' 'hooks/*' '.devcontainer/*.sh' '.devcontainer/*.json' '*.md' 'build.sbt' 'project/*.scala' \
      ':(exclude)scripts/test-*.sh' ':(exclude)CHANGELOG.md' ':(exclude)changelog.d/**' ':(exclude)docs/blog/**' \
      ':(exclude)docs/_posts/**' ':(exclude)docs/design/**' ':(exclude)docs/rfcs/**' ':(exclude)docs/superpowers/**'
  )
fi

FIX="${SBT_INVOCATIONS_FIX:-}" python3 -I - "${files[@]}" <<'PY'
import os, re, shlex, sys

END = re.compile(r'\s+(?:\|\|?|&&|;|\d?>>?\S*|<\S*)(?:\s|$)|\s*`|\s+#\s|\)\s*$|\\$')

def split_call(rest):
    """(the sbt call's argument text, its words) for the text after `sbt `, cut where the command ends."""
    m = END.search(rest)
    text = rest[: m.start()] if m else rest
    text = text.rstrip()
    try:
        return text, shlex.split(text, posix=True)
    except ValueError:
        return text, None

def offending(words):
    if words is None or any(w in ("--server", "-server") for w in words):
        return False
    cmds = [w for w in words if not w.startswith("-")]
    if cmds[:1] == ["new"]:
        return False
    # an array expanded into separate arguments ("${CMDS[@]}") is several commands
    return len(cmds) > 1 or any(re.search(r'\$\{\w+\[@\]\}|\$@', w) for w in cmds)

def joined(text, words):
    opts = [w for w in words if w.startswith("-")]
    cmds = [w for w in words if not w.startswith("-")]
    body = "; ".join(cmds)
    quoted = "'" + body + "'" if '"' in body else '"' + body + '"'
    return " ".join(opts + [quoted])

SHELL_POS = re.compile(r'(?:^\s*|[;&|(]\s*|\$\(\s*|\b(?:then|do|else|exec)\s+|retry-on-transient-network\.sh\s+)sbt\s+')
JSON_POS = re.compile(r'"sbt\s+')

fix = bool(os.environ.get("FIX"))
problems = []
for path in sys.argv[1:]:
    try:
        lines = open(path, encoding="utf-8").read().split("\n")
    except (OSError, UnicodeDecodeError):
        continue
    md, scala, js = path.endswith(".md"), path.endswith((".sbt", ".scala")), path.endswith(".json")
    fence, changed = False, False
    for i, line in enumerate(lines):
        if "sbt-invocations: allow" in line:
            continue
        spans = []  # (start of the argument text, the text after `sbt `)
        if md and line.lstrip().startswith("```"):
            fence = not fence
            continue
        if md and fence:
            m = re.match(r'^(\s*(?:\$\s+)?)sbt\s+', line)
            if m:
                spans.append(m.end())
        elif md or scala:
            if scala and "//" not in line and not line.lstrip().startswith("*"):
                continue
            for m in re.finditer(r'`sbt\s+', line):
                spans.append(m.end())
        elif js:
            spans += [m.end() for m in JSON_POS.finditer(line)]
        else:
            if line.lstrip().startswith("#"):
                continue
            spans += [m.end() for m in SHELL_POS.finditer(line)]
        for start in sorted(spans, reverse=True):
            rest = line[start:]
            if js:
                rest = rest.split('"')[0] if not rest.startswith('\\"') else rest
            text, words = split_call(rest)
            if offending(words):
                problems.append(f"{path}:{i + 1}: sbt {text}")
                if fix and not any("[@]" in w or "$@" in w for w in words):
                    line = line[:start] + joined(text, words) + line[start + len(text):]
                    changed = True
        lines[i] = line
    if fix and changed:
        open(path, "w", encoding="utf-8").write("\n".join(lines))
if problems:
    print("sbt called with several commands as separate arguments; sbt 2's native client joins them into one command")
    print('line. Write them as one argument (sbt "a; b") or an alias (#3191):')
    for p in problems:
        print("  " + p)
    sys.exit(0 if fix else 1)
print(f"OK: no multi-argument sbt call in {len(sys.argv) - 1} files")
PY
