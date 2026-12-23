# The docs site v2

The new documentation site (#3770): [Starlight](https://starlight.astro.build/), built from `docs/` by the converter
in `convert/`. Content is written in `docs/` only; nothing here is a copy of it. The framework choice is recorded in
[docs/design/docs-site-v2-framework.md](../docs/design/docs-site-v2-framework.md).

| Path | What it is |
|---|---|
| `build.sh <ref> <base>` | builds `docs/` at one git ref as one version, into `out/site<base>` |
| `versions.yml` | the versions: each one's ref, folder and kind; `preview` |
| `frozen/` | the Gemfile and its lock that the frozen Jekyll versions are built with (`bundle install` there) |
| `versions/` | `versions.yml` parsed, `/versions.json`, the merge into the Pages artifact, the site's root, the frozen Jekyll build |
| `convert/` | the converter: `docs/` (Jekyll, kramdown, Liquid) to Starlight content |
| `ia/` | the tabs and the page map (`ia/page-map.json`) |
| `landing/` | the home, landing and community pages |
| `src/` | the theme's components: header, tabs, version menu, banner, head |

## Versions

Each version is built from its own git ref into its own folder, with the current `site/` code. `versions.yml` lists
them; today:

| Version | Ref | Folder | Kind |
|---|---|---|---|
| 1.1 (latest) | `docs-1.1.0` (`v1.1.0` plus docs fixes) | `/1.1/` | Starlight |
| next | `main` | `/next/` | Starlight |
| 1.0 | `v1.0.0` | `/1.0/` | Jekyll, frozen: the 1.0 site as it was built, marked `noindex` |

The Scaladoc is not built per version: every version links the live site's `/scaladoc/`.

A page whose `since:` front matter is newer than the release a version documents gets a "New in X.Y" badge under its
heading and beside its sidebar entry (#3779). That release is the tag's own for a release tag (`v1.1.0`, which
build.sh passes as `--release`), and otherwise `latest_release` in the ref's `docs/_data/project.yml`: so `/next/` and
the `/1.1/` preview label what 1.0.0 does not have. The front-matter contract (`type`, `module`, `since`) is in
CONTRIBUTING.md and checked by `scripts/check-doc-front-matter.sh`.

```bash
cd site
npm ci
node versions/cli.ts build --kind starlight          # every Starlight version into out/site/<version>/
node versions/cli.ts build --kind jekyll --bundle-dir frozen    # the frozen ones (needs Ruby 3.2 and frozen/'s bundle)
node versions/cli.ts json                            # out/site/versions.json, for the version menu
python3 -m http.server -d out/site 4321              # any static server rooted at out/site
```

`site/build.sh . /next/` builds the working tree's `docs/` instead of a ref, for editing.

### Where it deploys

`.github/workflows/pages.yml` assembles the whole of llm4s.org in `site/out/root` and deploys it: the Scaladoc
(`/scaladoc/`, from the checkout), every version of `versions.yml` under its folder with `/versions.json`,
`llms.txt` and its siblings for the latest version, and the root (`node versions/cli.ts root`, `versions/root.ts`):
`/` and every unversioned URL the Jekyll site served redirect into the latest version (into `next` for a page the
latest release does not have), with `404.html`, `robots.txt`, a `sitemap.xml` index of the latest version's sitemaps
and the Scaladoc's, and the news feeds. A Starlight version that fails to build, a failed check of the latest
version, a redirect to a missing page or a miss of the search gate fails the deploy; a frozen Jekyll version that
fails is left out with a warning. `docs-site.yml` runs the merge and the root on every pull request.

Only `next` is `noindex`, with the frozen versions. The latest version is frozen at its release tag: a docs fix on
`main` shows in `/next/` until the next release, or until the version's `ref` is pointed at a newer tag.

The versions share one asset pool, `/_assets/` (`versions/assets.ts`): the merge moves each version's images, fonts
and PDFs to `/_assets/<first 16 hex of the SHA-256>.<ext>`, one file for identical bytes in any version, and rewrites
the references to them (`src`, `href`, `srcset`, share-card meta, CSS `url()`, JSON-LD, feed `url`); share cards
stay absolute (`https://llm4s.org/_assets/...`). A file something no rewrite reaches names stays at its URL instead:
a Pagefind result's thumbnail (`meta.image` in the compressed fragments), Pagefind's own files, and a file whose
name a script, data file, sitemap or a feed's text mentions. A frozen Jekyll build then drops the `image_assets/`
files nothing links. So a release adds its pages, about 30 MB, and only the assets no earlier version has; GitHub Pages caps a
site at 1 GB. The merge plans all of it before writing anything, and fails, listing them, if any reference would
point at a missing file. `.github/workflows/docs-site.yml` builds every Starlight version on each pull request (`next` from the
pull request's own `docs/`, its page map strict), so a version that no longer builds fails there first.


### Checks

These checks run on every Starlight version that `docs-site.yml` builds, and on the latest version in `pages.yml`
before a deploy (#3784). `checks/run.sh <base>` runs them on one built version, and with `--search guides|all` it runs the search
gate as well.

| Check | Script | Covers |
|---|---|---|
| links in the content | `starlight-links-validator`, during `astro build` | internal links and anchors, plus `https://llm4s.org/...` addresses (`sameSitePolicy: 'validate'`); live-only paths (`/scaladoc/`, `/llms*.txt`, the feed) are skipped |
| theme links | `checks/links.ts` | every `href`, `src` and share image the build writes, theme included, resolves to a file of the version, another version or a live-only path |
| titles, descriptions | `scripts/check-doc-seo.sh --starlight` | each page's own `<title>` and description |
| share cards | `scripts/check-site-share-cards.sh --starlight` | each page's share card and structured data |
| sitemaps | `scripts/check-site-sitemaps.sh --starlight` | the version's `sitemap-index.xml`: every page it serves and nothing else |
| navigation | `checks/nav.ts` | every page can be reached from a tab, following each reached page's own sidebar (a landing page's cards), except those `ia/page-map.json` takes off the tabs; every tab links a page |
| search | `checks/search.ts` | each query of `scripts/search-queries.tsv`, typed into the rendered search box (Pagefind UI) in headless Chrome, finds its page in the top 3 |

The search gate runs on `/next/`. `docs-site.yml` runs the 9 guide queries, because it builds no Scaladoc.
`pages.yml` runs all 20 queries on the deployed `/next/`, which merges in a Pagefind index of the Scaladoc's types
(`search/scaladoc-index.ts`, served at `/scaladoc/pagefind/`, used by a build only when `DOCS_SCALADOC_SEARCH` names
it), and a miss fails the deploy. The source checks of `scripts/check-docs.sh` read `docs/` itself, so they
already cover both sites and are not ported.

Each build also writes `out/reports<base>`. It holds `path-map.json`, which maps each source `.md` file to its live
URL, its URL in this version and its `redirect_from` URLs; the root's redirects and `llms.txt` read it. It also holds the
page map's `ia.json` and the `project.yml` that the checks read.

### At a release

Add the new version (`ref: vX.Y.0`, `latest: true`) and remove `latest` from the previous one.

## The cutover

The cutover (#3785) made this site the live one. Source files did not move: a page's URL already follows its path
under `docs/` (plus the version), so the snippet build, `skip.txt` and the specs keep their paths. The Scaladoc is not
built per version.

Jekyll's own files are gone from `main`: its layouts, styles, plugins, the includes no page uses, and the Jekyll modes of
the site check scripts. What `docs/` keeps from it is what the converter reads: `_config.yml` (the title, the share
cards under `defaults`, `exclude`, and the values pages name as `site.*`), `_data/`, `_posts/`, the `_includes/` that
pages include, and each page's `redirect_from`. The frozen 1.0 build takes everything from the `v1.0.0` tree except
its gems, which are pinned here in `frozen/Gemfile.lock` (the same files as at `v1.0.0`).
