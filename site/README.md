# The docs site v2

The new documentation site (#3770): [Starlight](https://starlight.astro.build/), built from `docs/` by the converter
in `convert/`. Content is written in `docs/` only; nothing here is a copy of it. The framework choice is recorded in
[docs/design/docs-site-v2-framework.md](../docs/design/docs-site-v2-framework.md).

| Path | What it is |
|---|---|
| `build.sh <ref> <base>` | builds `docs/` at one git ref as one version, into `out/site<base>` |
| `versions.yml` | the versions: each one's ref, folder and kind; `preview` |
| `versions/` | `versions.yml` parsed, `/versions.json`, the merge into the Pages artifact, the frozen Jekyll build |
| `convert/` | the converter: `docs/` (Jekyll, kramdown, Liquid) to Starlight content |
| `ia/` | the tabs and the page map (`ia/page-map.json`) |
| `landing/` | the home, landing and community pages |
| `src/` | the theme's components: header, tabs, version menu, banner, head |

## Versions

Each version is built from its own git ref into its own folder, with the current `site/` code. `versions.yml` lists
them; today:

| Version | Ref | Folder | Kind |
|---|---|---|---|
| 1.1 (latest) | `docs-1.1-preview` (`v1.1.0` from the release) | `/1.1/` | Starlight |
| next | `main` | `/next/` | Starlight |
| 1.0 | `v1.0.0` | `/1.0/` | Jekyll, frozen: the 1.0 site as it was built, marked `noindex` |

The Scaladoc is not built per version: every version links the live site's `/scaladoc/`.

```bash
cd site
npm ci
node versions/cli.ts build --kind starlight          # every Starlight version into out/site/<version>/
node versions/cli.ts build --kind jekyll --bundle-dir ../docs   # the frozen ones (needs Ruby 3.2 and docs/'s bundle)
node versions/cli.ts json                            # out/site/versions.json, for the version menu
python3 -m http.server -d out/site 4321              # any static server rooted at out/site
```

`site/build.sh . /next/` builds the working tree's `docs/` instead of a ref, for editing.

### Where it deploys

`.github/workflows/pages.yml` builds the live Jekyll site into `docs/_site`, checks it, then adds the versions
(`/1.1/`, `/next/`, `/1.0/`) and `/versions.json` to it before the upload. Nothing at the root changes: `/`,
`robots.txt`, the sitemaps and `llms*.txt` stay the live site's. A version that fails to build is left out with a
warning and never blocks the live deploy; the merge refuses, copying nothing, if the live site already has one of
those paths or `/_assets/`.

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

While `preview: true`, every Starlight page is `noindex` and carries a banner linking the live docs.

### At a release

- **1.1:** set the `1.1` version's `ref` to `v1.1.0`, then delete the `docs-1.1-preview` tag.
- **Later releases:** add the new version (`ref: vX.Y.0`, `latest: true`) and remove `latest` from the previous one.

## Cutover checklist

The cutover (#3785) makes the new site the live one, in one pull request just after a release tag. What flips:

1. **The root page:** `/` sends readers to the latest version (`/1.1/`, or whichever is `latest: true`).
2. **`robots.txt`:** the new site's, at the root, written by the deploy instead of `docs/robots.txt`.
3. **The sitemap:** a root sitemap index listing the latest version's sitemap (and the Scaladoc's), replacing
   jekyll-sitemap's `sitemap.xml`.
4. **Unversioned URLs:** redirects from every live URL with no version (`/guide/agents/`) to the same page under the
   latest version, from the page map and the file moves.
5. **`llms.txt` / `llms-full.txt` / `llm4s-rules.md`:** `scripts/generate-llms-txt.py` writes the latest version's
   URLs (`/1.1/...`), not the unversioned ones.
6. **`preview: false`** in `versions.yml`: the latest version loses its banner and `noindex` (`next` keeps both).
7. **Remove Jekyll:** the Jekyll build, its checks and its Ruby setup leave `pages.yml`; `docs/_config.yml`,
   `_layouts`, `_includes`, `_sass`, `_plugins` and the Gemfile go. The frozen Jekyll versions stay, built from their
   tags (they need `docs/`'s Gemfile from that tag, or a pinned one, once main has none).

Also decided at the cutover: whether the Scaladoc is built per version (a build-time and artifact-size cost).
