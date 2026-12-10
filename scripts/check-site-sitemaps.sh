#!/usr/bin/env bash
# Checks the built site's sitemaps (#2318): sitemap.xml lists guide pages only (no /scaladoc/ URL, no .pdf, and no more
# than MAX_URLS entries, so a new generated tree cannot flood it unnoticed), scaladoc-sitemap.xml exists and lists only
# /scaladoc/ pages, both are well-formed sitemap files, and robots.txt names both.
#
# Usage: scripts/check-site-sitemaps.sh [SITE_DIR] [SITE_URL]     (defaults: docs/_site, https://llm4s.org)
#        scripts/check-site-sitemaps.sh --starlight ROOT BASE [SITE_URL]
# MAX_URLS (default 600) is the ceiling for sitemap.xml; it held about 140 URLs when it was set, raise it deliberately.
#
# --starlight checks one version of the new docs site (#3784): ROOT is the folder served at the site's root
# (site/out/site), BASE the version's folder (/next/). Each version has its own sitemaps, Starlight's: BASE
# sitemap-index.xml lists sitemap-<n>.xml files of the same folder, which list only that version's pages (no /scaladoc/
# URL, no .pdf, at most MAX_URLS), each a page the version serves and not a redirect, and every page it serves but its
# 404 page and the redirects. No robots.txt is read: a version has none, and the root's is the live site's until the
# cutover (#3785) writes one naming the latest version's sitemap. docs-site.yml runs it on every version it builds.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STARLIGHT_BASE=""
if [ "${1:-}" = "--starlight" ]; then
  [ $# -ge 3 ] && [ $# -le 4 ] || { echo "usage: check-site-sitemaps.sh --starlight ROOT BASE [SITE_URL]" >&2; exit 2; }
  [[ "$3" =~ ^/([A-Za-z0-9._-]+/)+$ ]] || { echo "check-site-sitemaps.sh: BASE must look like /next/: $3" >&2; exit 2; }
  SITE_DIR="$2"
  STARLIGHT_BASE="$3"
  SITE_URL="${4:-https://llm4s.org}"
else
  SITE_DIR="${1:-$REPO_ROOT/docs/_site}"
  SITE_URL="${2:-https://llm4s.org}"
fi
export MAX_URLS="${MAX_URLS:-600}"
export STARLIGHT_BASE
exec python3 - "$SITE_DIR" "$SITE_URL" <<'PYEOF'
import os
import re
import sys
import xml.etree.ElementTree as ET

site, base = sys.argv[1], sys.argv[2].rstrip("/")
max_urls = int(os.environ["MAX_URLS"])
ns = "{http://www.sitemaps.org/schemas/sitemap/0.9}"
errors = []


def locs(name):
    path = os.path.join(site, name)
    if not os.path.isfile(path):
        errors.append(f"{name} is missing")
        return []
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as e:
        errors.append(f"{name} is not well-formed XML: {e}")
        return []
    if root.tag != ns + "urlset":
        errors.append(f"{name} root is {root.tag}, expected a sitemap <urlset>")
        return []
    found = []
    for url in root:
        loc = url.find(ns + "loc")
        if url.tag != ns + "url" or loc is None or not (loc.text or "").strip():
            errors.append(f"{name} has an entry without a <loc>")
        else:
            found.append(loc.text.strip())
    return found


def redirect(path):
    with open(path, encoding="utf-8", errors="replace") as f:
        head = f.read().split("</head>")[0]
    return re.search(r'http-equiv="refresh"', head, re.I) is not None


def starlight(vbase):
    """One version's sitemaps: the index, the sitemaps it lists, and the pages they list against the pages served."""
    vdir = os.path.join(site, vbase.strip("/"))
    prefix = base + vbase
    if not os.path.isdir(vdir):
        return [f"{vdir} is missing: build the version first"], 0
    index = os.path.join(vdir, "sitemap-index.xml")
    rel_index = vbase.lstrip("/") + "sitemap-index.xml"
    if not os.path.isfile(index):
        return [f"{rel_index} is missing"], 0
    try:
        root = ET.parse(index).getroot()
    except ET.ParseError as e:
        return [f"{rel_index} is not well-formed XML: {e}"], 0
    if root.tag != ns + "sitemapindex":
        return [f"{rel_index} root is {root.tag}, expected a <sitemapindex>"], 0
    listed = []
    for sm in root:
        loc = (sm.findtext(ns + "loc") or "").strip()
        if not loc.startswith(prefix) or "/" in loc[len(prefix):]:
            errors.append(f"{rel_index} lists {loc!r}, not a sitemap in {prefix}")
            continue
        listed += locs(vbase.lstrip("/") + loc[len(prefix):])
    if not listed and not errors:
        errors.append(f"{rel_index} lists no pages")
    if len(listed) > max_urls:
        errors.append(f"{vbase} sitemaps list {len(listed)} URLs, more than the {max_urls} allowed (MAX_URLS)")
    seen = set()
    for u in listed:
        if not u.startswith(prefix):
            errors.append(f"{vbase} sitemap lists a URL outside {prefix}: {u}")
            continue
        if "/scaladoc/" in u:
            errors.append(f"{vbase} sitemap lists a Scaladoc URL: {u}")
        if u.lower().endswith(".pdf"):
            errors.append(f"{vbase} sitemap lists a PDF: {u}")
        rel = u[len(prefix):]
        page = os.path.join(vdir, rel, "index.html") if rel == "" or rel.endswith("/") else os.path.join(vdir, rel)
        if not os.path.isfile(page):
            errors.append(f"{vbase} sitemap lists {u}, which the version does not serve")
        elif redirect(page):
            errors.append(f"{vbase} sitemap lists {u}, a redirect")
        seen.add(os.path.normpath(page))
    for dirpath, _, files in os.walk(vdir):
        for name in files:
            p = os.path.normpath(os.path.join(dirpath, name))
            rel = os.path.relpath(p, vdir).replace(os.sep, "/")
            if not name.endswith(".html") or rel == "404.html" or p in seen or redirect(p):
                continue
            errors.append(f"{vbase} serves {rel}, which its sitemaps do not list")
    return errors, len(listed)


star = os.environ.get("STARLIGHT_BASE", "")
if star:
    problems, n = starlight(star)
    if problems:
        for e in problems:
            print(f"::error::{e}")
        sys.exit(1)
    print(f"ok: {star} sitemaps list {n} URLs, every page the version serves and nothing else")
    sys.exit(0)

guide = locs("sitemap.xml")
if len(guide) > max_urls:
    errors.append(f"sitemap.xml lists {len(guide)} URLs, more than the {max_urls} allowed (MAX_URLS)")
for u in guide:
    if "/scaladoc/" in u:
        errors.append(f"sitemap.xml lists a Scaladoc URL: {u}")
    if u.lower().endswith(".pdf"):
        errors.append(f"sitemap.xml lists a PDF: {u}")
    if not u.startswith(base + "/"):
        errors.append(f"sitemap.xml lists a URL outside {base}: {u}")
if not guide and not errors:
    errors.append("sitemap.xml lists no URLs")

api = locs("scaladoc-sitemap.xml")
if len(api) > 50000:
    errors.append(f"scaladoc-sitemap.xml lists {len(api)} URLs, over the 50,000 limit")
for u in api:
    if not u.startswith(base + "/scaladoc/"):
        errors.append(f"scaladoc-sitemap.xml lists a non-Scaladoc URL: {u}")
if not api and not any(e.startswith("scaladoc-sitemap.xml") for e in errors):
    errors.append("scaladoc-sitemap.xml lists no URLs")

robots = os.path.join(site, "robots.txt")
text = open(robots, encoding="utf-8").read() if os.path.isfile(robots) else ""
for name in ("sitemap.xml", "scaladoc-sitemap.xml"):
    if f"Sitemap: {base}/{name}" not in text.splitlines():
        errors.append(f"robots.txt does not list Sitemap: {base}/{name}")

if errors:
    for e in errors:
        print(f"::error::{e}")
    sys.exit(1)
print(f"ok: sitemap.xml {len(guide)} URLs, scaladoc-sitemap.xml {len(api)} URLs, robots.txt lists both")
PYEOF
