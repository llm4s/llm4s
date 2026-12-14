#!/usr/bin/env bash
# Checks the docs pages' front-matter contract and the site's structure limits (#3779, part of #3770). The contract
# is in CONTRIBUTING.md, under Documentation ("Type, module, since").
#
# Pages checked: every page the site serves, as scripts/check-doc-seo.sh finds them: every docs/**/*.md with front
# matter, except under a directory Jekyll ignores (`_`-prefixed, other than `_posts`) and the paths `exclude:` in
# docs/_config.yml names (design records, repository-only files).
#
# Rules:
#   - type: every page declares one of start, tutorial, guide, recipe, reference, upgrade, evaluate, project,
#     community (#3770's "Rules for new pages" says which).
#   - module: optional; an artifact, or a list of them (`[llm4s-rag, llm4s-rag-testkit]`), each a published artifact
#     of docs/_data/modules.yml (generated from the build, so no sbt is needed here), none twice. Every published
#     artifact is some page's `module`. A page whose every module is unreleased (`released: false`) declares `since`.
#   - since: optional; `X.Y.Z`, the release that first shipped what the page documents, at most the next minor or
#     major after `latest_release` in docs/_data/project.yml. A page with no `since` documents what 1.0.0 already had.
#     The new site labels a page whose `since` is newer than the release it documents "New in X.Y" (site/convert).
#   - nav_order: an integer, where a page has one.
#   - length: a page over 800 lines is listed in scripts/doc-long-pages.txt.
#   - navigation: a group of site/ia/page-map.json (a section and group; the pages of a group are one list in the new
#     site's sidebar) has at most 12 pages on the sidebar, or is listed in scripts/doc-nav-groups.txt with its ceiling
#     (`*` for a collection that grows by design: a recipe per page, a page per release).
#
# Both lists are ratchets, like the coverage floors: they can only shrink. A listed page that is 800 lines or fewer,
# or no longer exists, fails until its line is deleted; a listed group fails when it grows past its ceiling, and at 12 pages or fewer until
# its line is deleted. A ceiling is not a count: a group that shrinks needs no edit, so removing a page never touches
# the list, and neither does adding one to a `*` collection. Never add a line or raise a ceiling: split the page, or
# place the new page in another group.
#
# Environment (for the tests): DOC_FM_ROOT is the repository root (default: this script's).
# Exit code 0 = every rule holds. Non-zero = each problem, one per line.
set -euo pipefail

REPO_ROOT="${DOC_FM_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
cd "$REPO_ROOT"

python3 - <<'PYEOF'
import json, pathlib, re, sys

TYPES = ("start", "tutorial", "guide", "recipe", "reference", "upgrade", "evaluate", "project", "community")
MAX_LINES, MAX_CHILDREN = 800, 12
LONG_PAGES = pathlib.Path("scripts/doc-long-pages.txt")
NAV_GROUPS = pathlib.Path("scripts/doc-nav-groups.txt")
VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
problems = []

def unquote(v):
    return v[1:-1] if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'" else v

def front_matter(text):
    """Top-level keys of the front matter: a scalar as its text, a flow or block list as a list of its items."""
    if not text.startswith("---"):
        return None
    end = text.find("\n---", 3)
    if end < 0:
        return None
    out, key = {}, None
    for line in text[3:end].splitlines():
        m = re.match(r"^([A-Za-z_][\w-]*)\s*:\s*(.*?)\s*$", line)
        if m:
            key, val = m.group(1), m.group(2)
            if val.startswith("[") and val.endswith("]"):
                out[key] = [unquote(x.strip()) for x in val[1:-1].split(",") if x.strip()]
            else:
                out[key] = unquote(val)
        elif key and re.match(r"^\s+-\s+", line):
            prev = out.get(key)
            out[key] = (prev if isinstance(prev, list) else []) + [unquote(re.sub(r"^\s+-\s+", "", line).strip())]
    return out

def jekyll_excludes():
    cfg = pathlib.Path("docs/_config.yml")
    if not cfg.exists():
        return []
    m = re.search(r"^exclude:[ \t]*\n((?:[ \t]*(?:-.*|#.*)?\n)+)", cfg.read_text(encoding="utf-8"), re.M)
    if not m:
        return []
    return [re.sub(r"\s+#.*$", "", l.strip()[1:]).strip().strip("\"'")
            for l in m.group(1).splitlines() if l.strip().startswith("-")]

def served(rel, excludes):
    parts = rel.split("/")
    if any(part.startswith(("_", ".")) and part != "_posts" for part in parts[:-1]):
        return False
    return not any(ex.endswith("/") and (rel + "/").startswith(ex) or rel == ex.rstrip("/") for ex in excludes)

def version(v):
    m = VERSION.match(v)
    return tuple(int(x) for x in m.groups()) if m else None

def listed(path):
    """The lines of an allowlist, without comments and blank lines."""
    if not path.exists():
        return []
    return [l.strip() for l in path.read_text(encoding="utf-8").splitlines() if l.strip() and not l.lstrip().startswith("#")]

# ---- the published modules and the release, from the generated catalogue and the project data
catalogue = pathlib.Path("docs/_data/modules.yml").read_text(encoding="utf-8") if pathlib.Path("docs/_data/modules.yml").exists() else ""
modules = {}
for m in re.finditer(r'artifact:\s*"([^"]+)"(.*?)(?=\n\s*- artifact:|\n\s*- name:|\Z)', catalogue, re.S):
    rel = re.search(r"released:\s*(\w+)", m.group(2))
    modules[m.group(1)] = not rel or rel.group(1) == "true"
if not modules:
    problems.append("docs/_data/modules.yml lists no artifact: run `sbt generateModulesCatalogue`")
project = pathlib.Path("docs/_data/project.yml")
latest = None
if project.exists():
    m = re.search(r'^latest_release:\s*"?([^"\s]+)"?', project.read_text(encoding="utf-8"), re.M)
    latest = version(m.group(1)) if m else None
if latest is None:
    problems.append("docs/_data/project.yml has no latest_release of the form X.Y.Z")

# ---- every page's front matter
root = pathlib.Path("docs")
excludes = jekyll_excludes()
pages = {}
for p in sorted(root.rglob("*.md")):
    rel = p.relative_to(root).as_posix()
    if not served(rel, excludes):
        continue
    text = p.read_text(encoding="utf-8")
    fm = front_matter(text)
    if fm is None:
        continue
    pages[rel] = (fm, text.count("\n") + (0 if text.endswith("\n") or not text else 1))

used = set()
for rel, (fm, _) in pages.items():
    where = f"docs/{rel}"
    t = fm.get("type")
    if not t:
        problems.append(f"{where}: no `type:`; declare one of {', '.join(TYPES)}")
    elif t not in TYPES:
        problems.append(f"{where}: type `{t}` is not one of {', '.join(TYPES)}")
    mods = fm.get("module")
    if mods is not None:
        mods = mods if isinstance(mods, list) else [mods]
        if not mods or any(not x for x in mods):
            problems.append(f"{where}: `module:` is empty; name a published artifact or remove the key")
        for x in mods:
            if x and x not in modules:
                problems.append(f"{where}: module `{x}` is not a published artifact of docs/_data/modules.yml")
        if len(set(mods)) != len(mods):
            problems.append(f"{where}: `module:` names an artifact twice")
        used.update(mods)
    since = fm.get("since")
    if since is not None:
        v = version(since) if isinstance(since, str) else None
        if v is None:
            problems.append(f"{where}: since `{since}` is not a release X.Y.Z")
        elif latest and v > (latest[0], latest[1] + 1, 0) and v != (latest[0] + 1, 0, 0):
            problems.append(f"{where}: since {since} is past the next release after {'.'.join(map(str, latest))}")
    elif mods and all(x in modules and not modules[x] for x in mods):
        problems.append(f"{where}: documents only unreleased modules ({', '.join(mods)}); declare the `since:` release")
    order = fm.get("nav_order")
    if order is not None and not re.fullmatch(r"-?\d+", str(order)):
        problems.append(f"{where}: nav_order `{order}` is not an integer")

for a in sorted(set(modules) - used):
    problems.append(f"published module {a} is no page's `module:`; add it to the page that documents it")

# ---- long pages: the ratchet
allowed_long = listed(LONG_PAGES)
long_pages = {rel for rel, (_, n) in pages.items() if n > MAX_LINES}
for rel in sorted(long_pages - set(allowed_long)):
    problems.append(f"docs/{rel}: {pages[rel][1]} lines, over {MAX_LINES}; split it (never add it to {LONG_PAGES})")
for rel in allowed_long:
    if rel not in pages:
        problems.append(f"{LONG_PAGES}: {rel} is not a page; delete its line")
    elif rel not in long_pages:
        problems.append(f"{LONG_PAGES}: {rel} is {pages[rel][1]} lines now, within {MAX_LINES}; delete its line")
if len(set(allowed_long)) != len(allowed_long):
    problems.append(f"{LONG_PAGES}: a page is listed twice")

# ---- navigation groups: the ratchet
page_map = pathlib.Path("site/ia/page-map.json")
counts = {}
if page_map.exists():
    for section, group, path, action, _ in json.loads(page_map.read_text(encoding="utf-8")):
        # off the sidebar: a section marked so, a page marked `off`, a page still to write, or one at no path of docs/
        if "off the sidebar" in section or action == "off" or path.startswith("new: ") or path not in pages:
            continue
        counts[(section, group)] = counts.get((section, group), 0) + 1
allowed_groups = {}
for line in listed(NAV_GROUPS):
    parts = [x.strip() for x in line.split("|")]
    if len(parts) != 3 or not (parts[2].isdigit() or parts[2] == "*"):
        problems.append(f"{NAV_GROUPS}: `{line}` is not `section | group | ceiling`")
        continue
    allowed_groups[(parts[0], parts[1])] = float("inf") if parts[2] == "*" else int(parts[2])
name = lambda k: f"{k[0]} > {k[1]}" if k[1] else k[0]
for k, n in sorted(counts.items()):
    cap = allowed_groups.get(k)
    if n > MAX_CHILDREN and cap is None:
        problems.append(f"site/ia/page-map.json: group '{name(k)}' has {n} pages, over {MAX_CHILDREN}; place a page in another group")
    elif cap is not None and n > cap:
        problems.append(f"site/ia/page-map.json: group '{name(k)}' has {n} pages, over its {cap} in {NAV_GROUPS}; place the new page in another group")
for k, cap in allowed_groups.items():
    n = counts.get(k, 0)
    if n <= MAX_CHILDREN:
        problems.append(f"{NAV_GROUPS}: group '{name(k)}' has {n} pages now, within {MAX_CHILDREN}; delete its line")

for p in problems:
    print(p)
if problems:
    print(f"\n{len(problems)} front-matter or structure problem(s); the contract is in CONTRIBUTING.md, under Documentation.", file=sys.stderr)
    sys.exit(1)
print(f"ok: {len(pages)} pages declare a type, {len(used)} of {len(modules)} published modules have a page, "
      f"{len(allowed_long)} long page(s) and {len(allowed_groups)} large group(s) on the ratchets")
PYEOF
