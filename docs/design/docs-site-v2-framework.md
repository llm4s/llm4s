# Docs site v2: which framework (spike)

**Measured:** 2026-12-09, on macOS arm64, Node 24.16, Python 3.15. Starlight 0.43.2 on Astro 7.4.14 with
starlight-sidebar-topics 0.9.0; Docusaurus 3.10.2 with @easyops-cn/docusaurus-search-local 0.55.3; Zensical 0.1.6.
**Question ([#3780](https://github.com/llm4s/llm4s/issues/3780), part of
[#3770](https://github.com/llm4s/llm4s/issues/3770)):** which framework replaces Jekyll and just-the-docs 0.10 for the
docs site, given top-level tabs, a version menu, a right-hand TOC, and versions built from git refs into folders
(`/1.1/`, `/next/`) from one copy of `docs/`?
**Prototype:** branch
[`docs-v2/framework-spike-prototype`](https://github.com/llm4s/llm4s/tree/docs-v2/framework-spike-prototype),
folder `site-spike/`. It is never merged.

## Decision

**Starlight (Astro).** It met every requirement in the spike except the search gate, which no candidate met yet
(see Search: an open requirement for #3784). Its search (Pagefind) is static, needs no service, and
can merge a second index, which is how the Scaladoc types get back into search. Every piece of its UI can be replaced
by a component, so the tabs and the version menu are our own small code, not patches to a theme. It builds the full
site in 6 to 14 seconds. Content stays plain `.md`, not MDX. The work it needs that the others do not is small and
belongs in the conversion script anyway: absolute links, and the tabs in the header.

Docusaurus is the fallback. Zensical is the closest fit on paper, but it is a 0.1 beta with no public extension API
and no native versioning yet, so it is not a base for the site through 1.x. Material for MkDocs is not a candidate:
it is in its final maintenance period, and its team now works on Zensical.

## Options

| | Starlight | Docusaurus | Zensical |
|---|---|---|---|
| Maintainer, status | Astro core team; 0.x, frequent minor releases | Meta; 3.x stable, v4 in progress | Material for MkDocs team; Beta, 0.1.x released weekly |
| Content format | Markdown, or MDX by choice | MDX by default; `markdown.format: 'detect'` keeps `.md` as CommonMark | Python-Markdown and its extensions |
| Top-level tabs | Not built in: starlight-sidebar-topics plus a header override | Built in: one `docSidebar` navbar item per tab | Built in: `navigation.tabs` |
| Right-hand TOC | Built in | Built in | Built in |
| Version menu for ref-built folders | Our component reading `/versions.json` | Our navbar item reading `/versions.json` (its own versioning copies `docs/` per version) | Built in: the `mike` provider reads `../versions.json`, no mike needed |
| Search | Pagefind, built in, static | Algolia DocSearch (a service) or a community local-search plugin | Built in, static |
| Link and anchor validation | Plugin (starlight-links-validator) | Built in (`onBrokenLinks`, `onBrokenAnchors`) | Built in, links and anchors |
| Extending it | Component overrides, Astro integrations, remark and rehype plugins | Swizzled React components, plugins | Template overrides; the Python module API is on the roadmap, offered first to paying Spark members |

Material for MkDocs was dropped before prototyping. Its maintainers put it in maintenance mode when Zensical launched
(November 2025), with critical fixes only. MkDocs itself has had no stable release since 1.6.1 (August 2024). Zensical builds
Material projects and keeps Material's configuration, so its prototype covers that family.

## What was built

`site-spike/convert.py`, a throwaway converter, reads `docs/` at a git ref (`git archive`, so the repository never holds
a second copy). It renders the Liquid as Jekyll would, rewrites the kramdown and just-the-docs constructs, and writes
each framework's content. `site-spike/build.sh` builds `docs-1.1-preview` into `/1.1/` and `main` into `/next/` for each
framework. It writes `/versions.json` beside the version folders and an `index.html` that sends `/` to `/1.1/`.

The spike set is twelve pages: the landing page, `getting-started/installation`, `first-example` (in the snippet
build), `ollama-quickstart` (callouts), `guide/agents/index` (Scaladoc includes), `guide/providers` (2,586 lines),
`examples/cookbook/fallback`, `reference/compatibility-matrix` and `support-policy` (tables generated from `_data` by
Liquid loops), `reference/migration` (10,660 lines), `guide/comparison`, and the 1.0.0 news post. Each page sits in one
tab (Learn / Guides / Reference / Upgrade / Evaluate / Project). To measure build time and search at full size, the
same scripts also built all 218 pages that Jekyll renders, from `main`.

A headless-Chrome check (`site-spike/search-eval/versions.mjs`) opened `/1.1/guide/providers/` on each build. It found
the six tabs, the right-hand TOC (104 to 105 links) and the version menu listing `next (main)` and `1.1 (preview)`.
Choosing `next` landed on `/next/guide/providers/` in all three.

## Evidence

### Build time

Wall-clock seconds for the framework build alone. The converter takes under a second for all 218 pages.

| | Starlight | Docusaurus | Zensical |
|---|---|---|---|
| Spike set, `/1.1/`, cold caches | 13.6 | 77.6 | 6.5 |
| Spike set, `/next/` | 11.7 | 41.6 | 4.8 |
| Full site (218 pages), first build | 14.0 | 48.4 | 10.1 |
| Full site, rebuild | 6.4 | 20.7 | 7.4 |
| Full site output | 31 MB | 49 MB | 35 MB |

Each version is a separate build, so a deploy of two versions plus `next` costs three of these. That is under a minute
for Starlight and Zensical, and two to four minutes for Docusaurus. The Scaladoc build is the same for every option.

### Search

`site-spike/search-eval/eval.mjs` runs 16 queries against each built site in headless Chrome: the nine guide queries in
`scripts/search-queries.tsv`, plus seven aimed at one section of a long page (Vertex AI, watsonx and Grok in
`guide/providers`; three sections of `guide/agents`; one slice of `reference/migration`). The eleven Scaladoc queries in
`search-queries.tsv` were not run, because no candidate indexed the Scaladoc in the spike. The three sites were read in
different ways, so the columns are not one measure:

- **Starlight (rendered):** typed into Starlight's search dialog, reading the result and sub-result links it shows.
- **Starlight (API):** Pagefind's JavaScript API with Starlight's ranking. Sub-results are re-ranked by their own match
  score, an order the dialog does not show.
- **Docusaurus:** the local-search plugin's rendered results page, one hit per heading.
- **Zensical:** typed into its rendered search dialog.

On the full 218-page site:

| | Starlight (rendered) | Starlight (API) | Docusaurus (rendered) | Zensical (rendered) |
|---|---|---|---|---|
| Expected page in the first 3 | 11 / 16 | 12 / 16 | 13 / 16 | 12 / 16 |
| Expected page in the first 5 | 13 / 16 | 14 / 16 | 14 / 16 | 15 / 16 |
| Long-page query shows the right section | 3 / 7 | 6 / 7 | 6 / 7 | 7 / 7 |

All three index by heading, so a hit on a long page can link the section. Starlight's dialog shows the expected page
about as often as the others, but it shows fewer of the right sections: the API finds them, and the dialog shows a
page's first sub-results. Most misses ranked a reasonable neighbour first (`context window management` found
`guide/context-window-pruning`). With Pagefind's own default ranking, rather than Starlight's (`pageLength: 0.1`), long
pages fell out of the results (9 / 16 in the first 3, 3 / 7 sections), so the search check must query the way the
site's search box does.

**The search gate is not met yet.** The Pages workflow fails unless every query in `scripts/search-queries.tsv` finds its
expected page in the first three. In Starlight, `api key` ranks `guide/providers` fifth and `tool calling` does not find
`getting-started/first-example` in the first five. Docusaurus and Zensical miss too (`api key` and `postgres vector store` in Docusaurus; those two plus
`tool calling` and `spring boot` in Zensical), so the gate does not separate the candidates.
**Before cutover, unified search (guides plus the merged Scaladoc index) must pass the existing check, all 20 queries
in the first three. This is an open requirement owned by #3784.** Matching Starlight's ranking alone is not enough. Cheap
levers, tried briefly:

- `termFrequency: 1` in Starlight's `pagefind.ranking` moves `api key` to second (and 13 / 16 in the first 3). It does
  not fix `tool calling`.
- A heavier title (`metaWeights: { title: 10 }`) made it worse.
- Still to try: a `data-pagefind-weight` on the H1 or description, page `description` and keywords as Pagefind
  metadata, or revisiting whether `first-example` is still the right answer for `tool calling` (the site now has
  `examples/cookbook/tool-calling`, which Pagefind ranks first).

**Met in #3784.** `site/checks/search.ts` types each query into the rendered search box in headless Chrome. All 20
queries now find their page in the first three on `/next/`, with Scaladoc's types merged in at `indexWeight: 0.05`.
The ranking was left alone. The fix was to revisit two expected pages:

- `api key` now expects `guide/secrets`, because the providers split (#3787) moved key handling out of `guide/providers`.
- `tool calling` now expects the tool-calling recipe, because `first-example` became Getting Started's "First call".

The candidates also differ in what else they can index. The current site adds the Scaladoc types to search. Pagefind can
add them with `addCustomRecord` or merge a Scaladoc index (`mergeIndex`). The Docusaurus local-search plugin indexes
only docs, blog and pages. Zensical's index format is internal and undocumented.

### Converting the Markdown

Rendering the Liquid in the converter (python-liquid, with Jekyll's `include` syntax and filters added) made the Liquid
framework-neutral. Every page rendered, including the `{% for %}` tables over `_data`, `{{ site.data.project.latest_release }}`
(147 uses) and the 33 `api.html` includes, which became Markdown links. On all 218 pages the only output that could not
be converted, identical for the three frameworks, is:

- 14 HTML include occurrences on five landing and community pages (`index`, `events`, `showcase`, `why-llm4s`,
  `community/index`). They render as raw HTML and lose their styling. Most of these pages leave the docs
  navigation in #3770; the landing page needs a hand-written component in any framework.
- Inline button attributes (`{: .btn .btn-primary }`) on two pages, which were dropped.

The differences between frameworks were all at the edges:

- **Links.** Jekyll resolves a relative link against `/guide/providers.html`, while the new sites serve
  `/guide/providers/`. So every link must be resolved to a site path first and then written again. Docusaurus and
  Zensical resolve and validate links to `.md` files. Starlight resolves none, so the converter writes absolute links
  that include the version's base. Docusaurus does not resolve `.md` links inside raw HTML either.
- **Anchors.** kramdown keeps runs of dashes (`slice-7-llm4s-agent---the-agent-runtime-leaves-core`). github-slugger
  (Starlight, Docusaurus) does the same. Zensical's default slugify collapses them and broke five anchors until it was
  set to `pymdownx.slugs`.
- **URLs.** Starlight's slugger drops dots and capitals: `migrations/v0.2.9-to-v0.3.0`, `rfcs/README` and the news post
  `llm4s-1.0.0` change URL, so they need redirects or a `slug:`. Docusaurus strips number prefixes from ids
  (`rfcs/0001-agent-baseline` becomes `agent-baseline`) unless `numberPrefixParser: false`.
- **Custom heading ids.** `{: #id }` (one use) has a Markdown syntax in Docusaurus and Zensical, but not in Starlight
  `.md`.

### Porting the checks in `scripts/check-docs.sh`

Content stays in `docs/` with today's syntax, and the converter renders it. So the checks that read the sources are
unchanged: doc versions, support table, `check-doc-seo.sh` source mode, `llms.txt`, cited issues, release post, API
links, tier drift, the Scala CLI and Mill quick starts, notebooks, Flink snippets, the DocsSpec tags and changelog
fragments. The same goes for `DocSnippets.scala` and `skip.txt`. Six checks change, whichever framework is chosen:

| Check | What changes |
|---|---|
| `check-doc-nav-order.sh` | just-the-docs `nav_order` under `parent` is gone. It becomes a check of the new front matter (#3771) |
| `check-doc-seo.sh --site` | Point it at `<out>/<version>/`. Starlight's `<title>` comes from `title` (the H1), so `search_title` becomes a `head` override |
| `check-site-share-cards.sh` | None of the three emits `og:image` by default: the converter adds it per page (Starlight `head`, Docusaurus `image`). Zensical needs a template override, and no `og:title` either |
| `check-site-sitemaps.sh` | Starlight writes `sitemap-index.xml` and `sitemap-0.xml` per version; Docusaurus and Zensical write `sitemap.xml`. A root index across versions is ours to write |
| `check-site-search.cjs` | Rewrite. It reimplements just-the-docs' lunr search. For Starlight, run Pagefind with the site's ranking (Node can build an index, but searching needs a browser runtime, as `search-eval` does) |
| `check-docs-site-links.sh` | Its 477 lines model Jekyll's URL rules. The framework's own validation replaces most of it: starlight-links-validator, or Docusaurus' and Zensical's built-in checks. The baseline of known broken links carries over |

### Long-term maintenance

- **Starlight** is 0.x and its minor releases do break things. Even the spike hit a peer-dependency move to Astro 7. Pin
  exact versions and upgrade on purpose. Its plugins (sidebar topics, links validator) come from a Starlight
  maintainer.
- **Docusaurus** is the most mature, but it is the heaviest stack (React, webpack, MDX). Its built-in versioning works
  against the ref-built model. Its good search is a hosted service, and the local alternative is a community plugin.
- **Zensical** is the best fit on paper: tabs, version menu and link validation are built in, and it was the fastest.
  But it reached 0.1.0 only on 2026-11-05 (0.0.x since May 2025). Its extension API and native versioning are roadmap items, the API reaching paying members
  first, and it brings a Python toolchain next to sbt and Node. If it reaches 1.0 with native versioning and a public
  module API, it is worth a second look at the next restructure. The converter makes that switch cheap.

## Risks and mitigations

- **Search gate.** No candidate passes today's check that all 20 queries find their page in the first three. #3784
  must get unified search (guides plus the merged Scaladoc index) through the existing check before cutover.
- **Starlight breaking changes.** Pin versions; one upgrade PR at a time, built against both refs.
- **Tabs are ours.** starlight-sidebar-topics gives the topics, and our `Header` override draws them as tabs. The spike
  put the tabs and the version menu in a `SocialIcons` override, which Starlight also draws in the mobile menu, so the
  menu appeared twice. The scaffold (#3782) overrides `Header` instead.
- **Absolute links.** The converter writes every internal link with the version's base, so link validation must run on
  the converted output (starlight-links-validator) or in the converter, never on `docs/` alone.
- **URL changes.** Dotted and capitalised file names change URL. The cutover (#3785) already adds redirects for moved
  files; these join that list, or get a `slug:`.
- **Old builds and new versions.** Each build reads `/versions.json` at run time, so a build of an old ref offers
  versions published after it. That file is the one thing every version shares: the deploy writes it, never a build.

## What the conversion script (#3781) must handle

From the spike, the hard parts:

1. **Liquid, rendered like Jekyll.** It needs Jekyll's `include x.html a="b"` syntax (read as `include.a`), its filters
   (`relative_url`, `absolute_url`, `date`, `jsonify`, `markdownify`), `site.data` with YAML dates as strings,
   `site.posts`, `site.time`, and `{% raw %}`. python-liquid 3 passes the render context as a filter's first argument.
2. **kramdown block attributes.** An attribute line right after a block applies to that block; one standing alone
   applies to the next. That decides which paragraph becomes a callout (`.note`, `.warning`, `.tip`, `.important`).
   `.note-title` takes its title from a blockquote's first line. The TOC comes in two forms (`1. TOC` / `{:toc}`, with
   or without the `Table of contents` heading). `.no_toc` is dropped, and the lead paragraph `.fs-6 .fw-300` (128 uses)
   needs a style decision.
3. **Links.** Resolve every relative link against the page's Jekyll URL, including `.html` suffixes, `index` pages,
   `permalink:` pages, post URLs and links inside raw HTML. Then write it again for the new URL scheme with the
   version's base.
4. **Titles.** just-the-docs has three: `title` is the navigation label, the H1 is the heading and `search_title` is
   the `<title>`. Starlight has one `title` (heading and `<title>`), plus `sidebar.label` and `head`.
5. **URL changes** for dotted and capitalised names, emitted as redirects.
6. **Scaladoc links** go to each version's own `/<version>/scaladoc/`, so the Scaladoc is built per ref too.
7. **Landing and community pages** with HTML includes are components, not conversions.
