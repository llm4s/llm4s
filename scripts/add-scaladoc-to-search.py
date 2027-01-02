#!/usr/bin/env python3
"""Prints the Scaladoc's types as search records, so one search finds guides and API pages (#2291).

    scripts/add-scaladoc-to-search.py --records <scaladoc-dir>

Reads the Scaladoc's own index, <scaladoc-dir>/scripts/searchData.js (the `sbt docs/doc` output), and prints one entry
per class, trait, object, enum and type alias as a JSON array of {title, content, relUrl}: the docs site builds its
Pagefind index of the Scaladoc from them (site/search/scaladoc-index.ts, #3784). A companion object is not listed
apart from its class, which links to it. Members (defs, vals) are left to the Scaladoc's own search.
"""
import json
import re
import sys
from pathlib import Path

KINDS = {"class", "trait", "object", "enum", "type"}


def fail(msg):
    print(f"::error::{msg}", file=sys.stderr)
    sys.exit(1)


def scaladoc_entries(search_js):
    text = search_js.read_text(encoding="utf-8").strip()
    m = re.match(r"^\s*pages\s*=\s*(\[.*\])\s*;?\s*$", text, flags=re.S)
    if not m:
        fail(f"{search_js} is not the Scaladoc search index this script reads (pages = [...])")
    pages = json.loads(m.group(1))
    types = [p for p in pages if p.get("k") in KINDS]
    classes = {(p["d"], p["n"]) for p in types if p["k"] != "object"}
    return [p for p in types if not (p["k"] == "object" and (p["d"], p["n"]) in classes)]


def type_records(search_js):
    """One search entry per type of the Scaladoc: its name, a line of text, and its path on the site."""
    records = []
    for p in scaladoc_entries(search_js):
        rel = "/scaladoc/" + p["l"].split("#")[0] + ("#" + p["l"].split("#", 1)[1] if p["k"] == "type" else "")
        fqn = f"{p['d']}.{p['n']}" if p["d"] else p["n"]
        kind = "type alias" if p["k"] == "type" else p["k"]
        records.append({"title": p["n"], "content": f"{fqn}: {kind} in {p['d']}. API reference (Scaladoc). ", "relUrl": rel})
    if not records:
        fail(f"{search_js} lists no types")
    return records


def main(argv):
    if len(argv) != 3 or argv[1] != "--records":
        fail("usage: add-scaladoc-to-search.py --records <scaladoc-dir>")
    search_js = Path(argv[2]) / "scripts" / "searchData.js"
    if not search_js.is_file():
        fail(f"{search_js} is missing: point --records at the `sbt docs/doc` output")
    print(json.dumps(type_records(search_js), ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main(sys.argv)
