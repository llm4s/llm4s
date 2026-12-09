"""Prints a mkdocs `nav:` with one top-level entry per tab (navigation.tabs makes each a tab), from spike-nav.json."""
import json, sys

TABS = ["Home", "Learn", "Guides", "Reference", "Upgrade", "Evaluate", "Project"]
nav = json.load(open(sys.argv[1]))
print("nav:")
for tab in TABS:
    pages = [p for p in nav if p["tab"] == tab]
    if tab == "Home":
        print(f"  - Home: {pages[0]['file']}")
        continue
    print(f"  - {tab}:")
    for p in pages:
        print(f"      - {json.dumps(p['label'])}: {p['file']}")
