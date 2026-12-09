#!/usr/bin/env python3
"""Throwaway converter for the #3780 framework spike. NOT the #3781 conversion script.

Reads a Jekyll docs tree (docs/ at some git ref), renders the Liquid the way Jekyll would, rewrites the
just-the-docs / kramdown constructs, and writes the pages listed in pages.tsv for one framework:

  convert.py --flavor starlight|docusaurus|zensical --src <docs dir> --out <content dir> --base /1.1/

It prints one line per construct it could not convert, so the spike can report what failed.
"""
import argparse, datetime, glob, json, os, posixpath, re, sys
from pathlib import Path

import yaml
from liquid import Environment, CachingFileSystemLoader, LaxLegacyParser

LIVE = "https://llm4s.org"
ADMONITIONS = {"note": "note", "tip": "tip", "warning": "caution", "important": "caution", "new": "tip"}
DOCU_ADMON = {"note": "note", "tip": "tip", "warning": "warning", "important": "info", "new": "tip"}
ZEN_ADMON = {"note": "note", "tip": "tip", "warning": "warning", "important": "important", "new": "tip"}
problems = []


def note(page, msg):
    problems.append(f"{page}: {msg}")


def split_front_matter(text):
    if text.startswith("---\n"):
        end = text.index("\n---", 4)
        return yaml.safe_load(text[4:end]) or {}, text[end + 4:].lstrip("\n")
    return None, text


# ---------------------------------------------------------------- Jekyll URLs of source pages

def jekyll_url(rel, fm):
    if fm and fm.get("permalink"):
        return fm["permalink"]
    m = re.match(r"_posts/(\d{4})-(\d\d)-(\d\d)-(.*)\.md$", rel)
    if m:
        return f"/news/{m[1]}/{m[2]}/{m[3]}/{m[4]}/"
    if rel.endswith("index.md"):
        return "/" + rel[: -len("index.md")]
    return "/" + rel[:-3] + ".html"


def page_id(url):
    """A Jekyll URL reduced to a key both /a/b.html, /a/b and /a/b/ share."""
    u = url.split("#")[0]
    if u.endswith(".html"):
        u = u[:-5]
    if u.endswith("/index"):
        u = u[:-5]
    return u.rstrip("/") or "/"


def out_path(rel):
    """Where a source page goes in the new tree: posts move under news/, everything else keeps its path."""
    m = re.match(r"_posts/(\d{4})-(\d\d)-(\d\d)-(.*)\.md$", rel)
    if m:
        # Jekyll serves /news/2026/11/25/llm4s-1.0.0/; Starlight's slugger drops the dots, so the spike uses dashes.
        return f"news/{m[1]}/{m[2]}/{m[3]}/{m[4].replace('.', '-')}.md"
    # Starlight (github-slugger) drops dots from a slug: migrations/v0.2.9-to-v0.3.0 needs a redirect at cutover.
    d, f = posixpath.split(rel[:-3])
    return posixpath.join(d, f.replace(".", "-").lower()) + ".md"  # and lower-cases it (rfcs/README)


def new_url(rel, base):
    p = out_path(rel)[:-3]
    if p == "index":
        return base
    if p.endswith("/index"):
        p = p[:-6]
    return base + p + "/"


# ---------------------------------------------------------------- Liquid

def stringify_dates(v):
    if isinstance(v, dict):
        return {k: stringify_dates(x) for k, x in v.items()}
    if isinstance(v, list):
        return [stringify_dates(x) for x in v]
    if isinstance(v, (datetime.date, datetime.datetime)):
        return v.isoformat()[:10]
    return v


def jekyll_date(_ctx, v, fmt="%Y-%m-%d", *_):
    d = datetime.date.today() if str(v) == "now" else datetime.date.fromisoformat(str(v)[:10])
    return d.strftime(fmt)


def build_liquid(src, config):
    data = {}
    for f in glob.glob(f"{src}/_data/*.yml"):
        data[Path(f).stem] = stringify_dates(yaml.safe_load(open(f)) or {})
    posts = []
    for f in sorted(glob.glob(f"{src}/_posts/*.md"), reverse=True):
        fm, _ = split_front_matter(open(f).read())
        rel = os.path.relpath(f, src)
        posts.append({**(fm or {}), "url": jekyll_url(rel, fm), "date": str((fm or {}).get("date", rel[7:17]))})
    site = {**config, "data": data, "posts": posts, "time": datetime.date.today().isoformat()}

    # Jekyll's include syntax (`include x.html a="b"`, read as include.a) rewritten to python-liquid's
    # (`include "x.html", include_a: "b"`) in the page and in every _includes file.
    inc_dir = Path(os.environ.get("SPIKE_TMP", "/tmp")) / "spike-includes"
    inc_dir.mkdir(parents=True, exist_ok=True)
    for f in glob.glob(f"{src}/_includes/**/*.html", recursive=True):
        t = open(f).read()
        t = re.sub(r"\binclude\.(\w+)", r"include_\1", t)
        t = jekyll_includes(t)
        dest = inc_dir / os.path.relpath(f, f"{src}/_includes")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(t)

    env = Environment(loader=CachingFileSystemLoader(str(inc_dir)), parser=LaxLegacyParser, strict_filters=False)
    env.filters["relative_url"] = lambda _ctx, v, *_: f"{LIVE}{v}" if str(v).startswith("/") else v
    env.filters["absolute_url"] = lambda _ctx, v, *_: f"{LIVE}{v}"
    env.filters["date"] = jekyll_date
    env.filters["jsonify"] = lambda _ctx, v, *_: json.dumps(v, default=str)
    env.filters["markdownify"] = lambda _ctx, v, *_: v
    env.filters["xml_escape"] = lambda _ctx, v, *_: v
    env.filters["date_to_xmlschema"] = lambda _ctx, v, *_: str(v)
    return env, site


def jekyll_includes(text):
    def repl(m):
        name, args = m[2], m[3]
        kw = [f"include_{k}: {v}" for k, v in re.findall(r'(\w+)=("[^"]*"|\'[^\']*\'|[\w.]+)', args)]
        return f'{{%{m[1]} include "{name}"{", " if kw else ""}{", ".join(kw)} %}}'
    return re.sub(r"\{%(-?)\s*include\s+([\w./-]+)\s*(.*?)-?%\}", repl, text)


def api_link(base, flavor):
    def repl(m):
        attrs = dict(re.findall(r'(\w+)="([^"]*)"', m[1]))
        t = attrs["t"]
        name = attrs.get("text") or t.split(".")[-1].replace("$", "")
        # The real build puts the Scaladoc beside each version: <base>scaladoc/. The spike has none, so it links live.
        return f'[`{name}`]({LIVE}/scaladoc/{t.replace(".", "/")}.html "{t.replace("$", "")} (API reference)")'
    return repl


# ---------------------------------------------------------------- kramdown / just-the-docs

TOC_BLOCK = re.compile(r"^(#+ Table of contents\n\{:[^}]*\}\n+)?1\. TOC\n\{:toc\}\n", re.M)
IAL_LINE = re.compile(r"^\{:\s*([^}]*)\}\s*$")


def split_blocks(lines):
    """Blank-line separated blocks, keeping fenced code as one block."""
    blocks, cur, fence = [], [], None
    for ln in lines:
        s = ln.lstrip()
        if fence:
            cur.append(ln)
            if s.startswith(fence):
                fence = None
            continue
        if s.startswith("```") or s.startswith("~~~"):
            fence = s[:3]
            cur.append(ln)
            continue
        if ln.strip() == "":
            if cur:
                blocks.append(cur)
            cur = []
            continue
        cur.append(ln)
    if cur:
        blocks.append(cur)
    return blocks


def admonition(kind, title, body, flavor):
    if flavor == "zensical":
        head = f'!!! {ZEN_ADMON.get(kind, "note")}' + (f' "{title}"' if title else "")
        return [head, ""] + ["    " + l if l else "" for l in body]
    k = (ADMONITIONS if flavor == "starlight" else DOCU_ADMON).get(kind, "note")
    return [f":::{k}" + (f"[{title}]" if title else "")] + body + [":::"]


def kramdown(rel, body, flavor):
    body = TOC_BLOCK.sub("", body)
    out_blocks, pending = [], None
    for blk in split_blocks(body.split("\n")):
        # An IAL on its own line after a block's last line applies to that block; alone, to the next block.
        attrs = []
        while blk and IAL_LINE.match(blk[-1]) and len(blk) > 1:
            attrs.insert(0, IAL_LINE.match(blk.pop())[1])
        if len(blk) == 1 and IAL_LINE.match(blk[0]):
            pending = IAL_LINE.match(blk[0])[1]
            continue
        while blk and IAL_LINE.match(blk[0]):
            pending = (pending or "") + " " + IAL_LINE.match(blk.pop(0))[1]
        if pending:
            attrs.append(pending)
            pending = None
        classes = " ".join(attrs).split()
        kinds = [c[1:] for c in classes if c[1:] in ADMONITIONS or c[1:] in ("note-title", "warning-title", "tip-title")]
        ids = [c[1:] for c in classes if c.startswith("#")]
        if ids and blk[0].startswith("#"):
            blk[0] = blk[0] + (f" {{#{ids[0]}}}" if flavor == "docusaurus" else f" {{ #{ids[0]} }}" if flavor == "zensical" else "")
            if flavor == "starlight":
                note(rel, f"heading id #{ids[0]} dropped (Starlight .md has no {{#id}} syntax without a rehype plugin)")
        if kinds:
            kind = kinds[0]
            title = None
            if kind.endswith("-title"):
                kind = kind[:-6]
                inner = [re.sub(r"^> ?", "", l) for l in blk]
                title, blk = inner[0].strip(), [l for l in inner[1:]]
                while blk and not blk[0].strip():
                    blk.pop(0)
            elif blk[0].startswith(">"):
                blk = [re.sub(r"^> ?", "", l) for l in blk]
            blk = admonition(kind, title, blk, flavor)
        unknown = [c for c in classes if c not in (".no_toc", ".text-delta", ".fs-6", ".fw-300", ".fs-9", ".btn",
                                                    ".btn-primary", ".mr-2") and c[1:] not in ADMONITIONS
                   and not c.startswith("#") and not c.endswith("-title")]
        for c in unknown:
            note(rel, f"kramdown class {c} dropped")
        out_blocks.append("\n".join(blk))
    text = "\n\n".join(out_blocks) + "\n"
    # Inline IALs, e.g. [Start](x){: .btn .btn-primary }
    n = len(re.findall(r"\{:[^}]*\}", text))
    text = re.sub(r"\{:\s*[^}]*\}", "", text)
    if n:
        note(rel, f"{n} inline kramdown attribute(s) dropped (buttons)")
    return text


# ---------------------------------------------------------------- links

LINK = re.compile(r"(\]\()([^)\s]+)((?:\s+\"[^\"]*\")?\))")
HREF = re.compile(r'(href=")([^"]+)(")')


def rewrite_links(rel, text, by_id, src_url, base, flavor, out_rel):
    def target(href, html=False):
        if re.match(r"^[a-z]+:|^#|^mailto:", href) or href.startswith("//"):
            return href
        path, _, frag = href.partition("#")
        if path.startswith("{{") or not path:
            return href
        abs_url = posixpath.normpath(posixpath.join(posixpath.dirname(src_url) if not src_url.endswith("/") else src_url, path))
        if path.endswith("/") and not abs_url.endswith("/"):
            abs_url += "/"
        key = page_id(abs_url)
        anchor = f"#{frag}" if frag else ""
        if key in by_id:
            tgt = by_id[key]
            if flavor == "starlight" or (html and flavor == "docusaurus"):
                # Starlight resolves no .md link, Docusaurus none inside raw HTML: absolute, base included
                return new_url(tgt, base) + anchor
            # Docusaurus and Zensical resolve (and validate) links to source files.
            return posixpath.relpath(out_path(tgt), posixpath.dirname(out_rel) or ".") + anchor
        if abs_url.startswith(("/image_assets", "/images")):
            return LIVE + abs_url + anchor
        return LIVE + abs_url + anchor  # a page outside the spike set: the live site

    text = LINK.sub(lambda m: m[1] + target(m[2]) + m[3], text)
    return HREF.sub(lambda m: m[1] + target(m[2], html=True) + m[3], text)


# ---------------------------------------------------------------- front matter

def front_matter(rel, fm, title, flavor, order, tab):
    desc = fm.get("description")
    label = fm.get("title")
    if flavor == "starlight":
        out = {"title": title, "description": desc, "sidebar": {"label": label, "order": order}}
        if rel == "index.md":
            out = {"title": title, "description": desc, "template": "splash"}
        if fm.get("search_title"):
            out["head"] = [{"tag": "title", "content": fm["search_title"]}]
    elif flavor == "docusaurus":
        out = {"title": title, "description": desc, "sidebar_label": label, "sidebar_position": order}
        if rel == "index.md":
            out = {"title": title, "description": desc, "slug": "/", "hide_table_of_contents": True}
        if fm.get("search_title"):
            out["title"] = fm["search_title"]  # Docusaurus' title is the <title>; the H1 stays in the body
    else:
        out = {"title": label, "description": desc}
        if rel == "index.md":
            out["hide"] = ["navigation", "toc"]
    return "---\n" + yaml.safe_dump({k: v for k, v in out.items() if v is not None}, sort_keys=False,
                                     allow_unicode=True, width=1000) + "---\n\n"


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--flavor", required=True, choices=["starlight", "docusaurus", "zensical"])
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--base", required=True)
    ap.add_argument("--pages", default=str(Path(__file__).with_name("pages.tsv")))
    a = ap.parse_args()

    config = yaml.safe_load(open(f"{a.src}/_config.yml"))
    env, site = build_liquid(a.src, config)
    pages = [l.split("\t") for l in open(a.pages).read().splitlines() if l and not l.startswith("#")]
    fms = {rel: split_front_matter(open(f"{a.src}/{rel}").read())[0] for _, rel in pages}
    by_id = {page_id(jekyll_url(rel, fms[rel])): rel for _, rel in pages}
    nav = []
    for i, (tab, rel) in enumerate(pages):
        fm, body = split_front_matter(open(f"{a.src}/{rel}").read())
        fm = fm or {}
        src_url = jekyll_url(rel, fm)
        n_api = len(re.findall(r"include api\.html", body))
        body = re.sub(r"\{%-?\s*include api\.html(.*?)-?%\}", api_link(a.base, a.flavor), body)
        for inc in sorted(set(re.findall(r"\{%-?\s*include\s+([\w./-]+)", body))):
            note(rel, f"include {inc} rendered as raw HTML from _includes (styling lost: needs a framework component)")
        try:
            body = env.parse(jekyll_includes(body)).render({"site": site, "page": fm, "paginator": {}})
        except Exception as e:  # noqa: BLE001 - spike: report and carry on with the unrendered page
            note(rel, f"Liquid render failed: {e}")
        if "{{" in body or "{%" in body:
            note(rel, "Liquid left in output (inside a {% raw %} block or unrendered)")
        body = kramdown(rel, body, a.flavor)
        out_rel = out_path(rel)
        body = rewrite_links(rel, body, by_id, src_url, a.base, a.flavor, out_rel)
        m = re.search(r"^# (.+)$", body, re.M)
        title = m[1].strip() if m else fm.get("title", rel)
        if a.flavor == "starlight" and m:
            body = body[: m.start()] + body[m.end():].lstrip("\n")  # Starlight renders the title itself
        if a.flavor == "zensical" and not m:
            body = f"# {title}\n\n" + body
        if a.flavor == "docusaurus":
            # Docusaurus' CommonMark mode still reads {...} after a heading as an id and <!-- as MDX in .mdx only.
            pass
        dest = Path(a.out) / out_rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(front_matter(rel, fm, title, a.flavor, i, tab) + body)
        nav.append({"tab": tab, "file": out_rel, "label": fm.get("title"), "order": i, "api_links": n_api})
    (Path(a.out) / ".." / "spike-nav.json").resolve().write_text(json.dumps(nav, indent=1))
    for p in problems:
        print(f"[convert:{a.flavor}] {p}", file=sys.stderr)


if __name__ == "__main__":
    main()
